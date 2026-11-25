package dev.adityaraj.steadyflow.worker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import dev.adityaraj.steadyflow.engine.Backoff;
import dev.adityaraj.steadyflow.engine.StepProcessor;
import dev.adityaraj.steadyflow.engine.WorkflowEngine;
import dev.adityaraj.steadyflow.engine.api.Decision;
import dev.adityaraj.steadyflow.engine.api.EngineSettings;
import dev.adityaraj.steadyflow.engine.api.RetryPolicy;
import dev.adityaraj.steadyflow.engine.api.StepDefinition;
import dev.adityaraj.steadyflow.engine.api.StepHandler;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.engine.api.WorkflowRegistry;
import dev.adityaraj.steadyflow.engine.api.WorkflowStatus;
import dev.adityaraj.steadyflow.engine.api.WorkflowView;
import dev.adityaraj.steadyflow.engine.internal.ClaimedTask;
import dev.adityaraj.steadyflow.engine.testing.EngineTestDatabase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Milestone M3 acceptance with real workers and short leases: crash recovery (S-1), stalled workers (S-2),
 * retries ending in the dead-letter queue (S-4), heartbeats, and graceful shutdown (S-6).
 */
class WorkerReliabilityIT {

    private static final Duration LEASE = Duration.ofMillis(600);
    private static final RetryPolicy RETRY = new RetryPolicy(Duration.ofMillis(20), Duration.ofMillis(100), 3);
    private static final EngineSettings ENGINE = new EngineSettings(LEASE, RETRY, Duration.ofSeconds(10), Duration.ofSeconds(1));
    private static final WorkerSettings WORKER =
            new WorkerSettings(4, Duration.ofMillis(20), Duration.ofMillis(50), Duration.ofSeconds(5), Duration.ofSeconds(5));

    private static EngineTestDatabase db;
    private final List<Worker> started = new java.util.ArrayList<>();

    @BeforeAll
    static void startDatabase() {
        db = new EngineTestDatabase();
        db.jdbc.sql("CREATE TABLE IF NOT EXISTS hook_writes (workflow_id uuid, attempt int)").update();
    }

    @AfterAll
    static void stopDatabase() {
        db.close();
    }

    @BeforeEach
    void reset() {
        db.reset();
        db.jdbc.sql("TRUNCATE hook_writes").update();
    }

    @AfterEach
    void stopWorkers() {
        started.forEach(Worker::stop);
    }

    @Test
    void aTaskAbandonedByACrashedWorkerIsReclaimedAfterItsLeaseExpires() {
        // S-1: a worker claims the task and dies before doing anything else.
        WorkflowRegistry registry = registry(c -> StepResult.completed("{\"attempt\":" + c.attempt() + "}"), ENGINE);
        UUID id = engine(registry).start("t", "k", "p", "{}").workflowId();
        assertThat(db.tasks.claim("crashed", 1, LEASE)).hasSize(1);
        long crashedAt = System.nanoTime();

        start(worker("w1", registry, WORKER));
        awaitStatus(registry, id, WorkflowStatus.COMPLETED, Duration.ofSeconds(10));

        assertThat(Duration.ofNanos(System.nanoTime() - crashedAt)).as("not before the lease expired")
                .isGreaterThanOrEqualTo(LEASE.minusMillis(50));
        WorkflowView.StepView step = engine(registry).inspect(id).orElseThrow().steps().getFirst();
        assertThat(step.output()).contains("{\"attempt\": 2}");
        assertThat(step.attempts()).singleElement().satisfies(a -> {
            assertThat(a.attempt()).as("the crashed claim counted as attempt 1").isEqualTo(2);
            assertThat(a.workerId()).isEqualTo("w1");
        });
    }

    @Test
    void aStalledWorkersLateResultIsRejected() throws Exception {
        // S-2: worker A stalls (no heartbeats, as in a long GC pause) past its lease; worker B takes over.
        CountDownLatch resumeA = new CountDownLatch(1);
        CountDownLatch aIsRunning = new CountDownLatch(1);
        StepHandler handler = c -> {
            if (c.attempt() == 1) {
                aIsRunning.countDown();
                resumeA.await();
            }
            return StepResult.completed("{\"by\":" + c.attempt() + "}").withHook(d -> db.jdbc
                    .sql("INSERT INTO hook_writes VALUES (:id, :a)").param("id", c.workflowId()).param("a", c.attempt()).update());
        };
        WorkflowRegistry registry = registry(handler, ENGINE);
        UUID id = engine(registry).start("t", "k", "p", "{}").workflowId();
        ClaimedTask claimedByA = db.tasks.claim("stalled-a", 1, LEASE).getFirst();
        StepProcessor processorA = processor(registry, "stalled-a", ENGINE);
        CompletableFuture<Optional<Decision>> resultA = CompletableFuture.supplyAsync(() -> processorA.process(claimedByA));
        assertThat(aIsRunning.await(5, TimeUnit.SECONDS)).isTrue();

        start(worker("b", registry, WORKER));
        awaitStatus(registry, id, WorkflowStatus.COMPLETED, Duration.ofSeconds(10));
        resumeA.countDown();

        assertThat(resultA.get(5, TimeUnit.SECONDS)).as("A's late result is discarded").isEmpty();
        assertThat(engine(registry).inspect(id).orElseThrow().steps().getFirst().output()).contains("{\"by\": 2}");
        assertThat(db.jdbc.sql("SELECT attempt FROM hook_writes").query(Integer.class).list())
                .as("only B's hook committed").containsExactly(2);
    }

    @Test
    void heartbeatsKeepALongStepsLeaseSoNoOtherWorkerTakesIt() {
        AtomicInteger runs = new AtomicInteger();
        // The step runs for five leases. Without heartbeats, the second worker would claim it again.
        WorkflowRegistry registry = registry(c -> {
            runs.incrementAndGet();
            Thread.sleep(LEASE.multipliedBy(5));
            return StepResult.completed(null);
        }, ENGINE);
        UUID id = engine(registry).start("t", "k", "p", "{}").workflowId();

        start(worker("w1", registry, WORKER));
        start(worker("w2", registry, WORKER));
        awaitStatus(registry, id, WorkflowStatus.COMPLETED, Duration.ofSeconds(15));

        assertThat(runs).hasValue(1);
        assertThat(engine(registry).inspect(id).orElseThrow().steps().getFirst().attempts()).hasSize(1);
    }

    @Test
    void aHeartbeatThatFindsTheLeaseLostInterruptsTheStep() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        WorkflowRegistry registry = registry(c -> {
            running.countDown();
            try {
                Thread.sleep(Duration.ofMinutes(1));
            } catch (InterruptedException e) {
                interrupted.countDown();
                throw e;
            }
            return StepResult.completed(null);
        }, ENGINE);
        UUID id = engine(registry).start("t", "k", "p", "{}").workflowId();
        start(worker("w1", registry, WORKER));
        assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();

        // Another worker takes the task over (as if this worker's lease had expired), and holds it for a while.
        db.jdbc.sql("UPDATE engine.task SET lease_token = lease_token + 1, lease_owner = 'other', "
                + "run_at = now() + interval '1 minute'").update();

        assertThat(interrupted.await(LEASE.multipliedBy(3).toMillis(), TimeUnit.MILLISECONDS))
                .as("the next heartbeat notices within lease/3, and the step is interrupted").isTrue();
        WorkflowView view = engine(registry).inspect(id).orElseThrow();
        assertThat(view.status()).isEqualTo(WorkflowStatus.RUNNING);
        assertThat(view.steps().getFirst().attempts()).singleElement()
                .satisfies(a -> assertThat(a.outcome()).as("nothing was recorded").isEmpty());
        assertThat(db.jdbc.sql("SELECT lease_owner FROM engine.task").query(String.class).single()).isEqualTo("other");
    }

    @Test
    void retriesWithBackoffEndInTheDeadLetterQueue() {
        // S-4 and S-11 with a poison step: it fails every time, and other work still flows past it.
        WorkflowRegistry registry = new WorkflowRegistry(List.of(
                new WorkflowDefinition("poison", List.of(step(c -> StepResult.retry("HTTP 503")))),
                new WorkflowDefinition("fine", List.of(step(c -> StepResult.completed(null))))));
        UUID poison = engine(registry).start("poison", "p", "p", "{}").workflowId();
        UUID[] fine = new UUID[10];
        for (int i = 0; i < fine.length; i++) {
            fine[i] = engine(registry).start("fine", "f" + i, "p", "{}").workflowId();
        }

        start(worker("w1", registry, WORKER));
        awaitStatus(registry, poison, WorkflowStatus.DEAD_LETTERED, Duration.ofSeconds(10));
        for (UUID id : fine) {
            awaitStatus(registry, id, WorkflowStatus.COMPLETED, Duration.ofSeconds(10));
        }

        WorkflowView.StepView step = engine(registry).inspect(poison).orElseThrow().steps().getFirst();
        assertThat(step.attempts()).extracting(a -> a.outcome().orElseThrow()).containsExactly("RETRY", "RETRY", "RETRY");
        assertThat(step.lastError()).hasValueSatisfying(e -> assertThat(e).contains("HTTP 503").contains("exhausted"));
    }

    @Test
    void shutdownReturnsAnUnfinishedTaskWithoutCountingTheAttempt() throws Exception {
        // S-6: the step outlives the grace period, so the worker gives it back on the way out.
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        StepHandler handler = c -> {
            if (c.attempt() == 1 && running.getCount() > 0) {
                running.countDown();
                try {
                    Thread.sleep(Duration.ofMinutes(1));
                } catch (InterruptedException e) {
                    interrupted.countDown();
                    throw e;
                }
            }
            return StepResult.completed("{\"attempt\":" + c.attempt() + "}");
        };
        WorkflowRegistry registry = registry(handler, ENGINE);
        UUID id = engine(registry).start("t", "k", "p", "{}").workflowId();
        WorkerSettings shortGrace = new WorkerSettings(4, Duration.ofMillis(20), Duration.ofMillis(50),
                Duration.ofMillis(300), Duration.ofSeconds(5));
        Worker first = worker("first", registry, shortGrace);
        first.start();
        assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();

        first.stop();

        assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(db.jdbc.sql("SELECT attempt FROM engine.task").query(Integer.class).single()).isZero();
        assertThat(db.jdbc.sql("SELECT run_at <= now() FROM engine.task").query(Boolean.class).single())
                .as("due at once, not after the lease").isTrue();
        assertThat(engine(registry).inspect(id).orElseThrow().steps().getFirst().attempts()).isEmpty();

        start(worker("second", registry, WORKER));
        awaitStatus(registry, id, WorkflowStatus.COMPLETED, Duration.ofSeconds(10));
        WorkflowView.StepView step = engine(registry).inspect(id).orElseThrow().steps().getFirst();
        assertThat(step.output()).contains("{\"attempt\": 1}");
        assertThat(step.attempts()).singleElement().satisfies(a -> assertThat(a.workerId()).isEqualTo("second"));
    }

    @Test
    void shutdownLetsAStepThatFinishesWithinTheGracePeriodComplete() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        WorkflowRegistry registry = registry(c -> {
            running.countDown();
            Thread.sleep(300);
            return StepResult.completed(null);
        }, ENGINE);
        UUID id = engine(registry).start("t", "k", "p", "{}").workflowId();
        Worker worker = worker("w1", registry, WORKER);
        worker.start();
        assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();

        worker.stop();

        assertThat(engine(registry).inspect(id).orElseThrow().status()).isEqualTo(WorkflowStatus.COMPLETED);
    }

    private Worker start(Worker worker) {
        started.add(worker);
        worker.start();
        return worker;
    }

    private static Worker worker(String id, WorkflowRegistry registry, WorkerSettings settings) {
        return new Worker(id, db.tasks, processor(registry, id, ENGINE), ENGINE, settings, EngineTestDatabase.metrics());
    }

    private static StepProcessor processor(WorkflowRegistry registry, String id, EngineSettings settings) {
        return new StepProcessor(registry, db.workflows, db.steps, db.tasks, db.transaction, settings,
                new Backoff(new Random()), EngineTestDatabase.metrics(), id);
    }

    private static WorkflowEngine engine(WorkflowRegistry registry) {
        return db.engine(registry);
    }

    private static StepDefinition step(StepHandler handler) {
        return new StepDefinition("only", handler, RETRY, ENGINE.defaultExecutionTimeout());
    }

    private static WorkflowRegistry registry(StepHandler handler, EngineSettings settings) {
        return new WorkflowRegistry(List.of(new WorkflowDefinition("t", List.of(
                new StepDefinition("only", handler, RETRY, settings.defaultExecutionTimeout())))));
    }

    private static void awaitStatus(WorkflowRegistry registry, UUID id, WorkflowStatus status, Duration timeout) {
        await("workflow " + id + " to be " + status, timeout,
                () -> engine(registry).inspect(id).orElseThrow().status() == status);
    }

    private static void await(String what, Duration timeout, BooleanSupplier condition) {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for " + what, e);
            }
        }
        throw new AssertionError("timed out after " + timeout + " waiting for " + what);
    }
}

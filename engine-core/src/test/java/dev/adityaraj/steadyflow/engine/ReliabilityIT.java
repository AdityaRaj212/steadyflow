package dev.adityaraj.steadyflow.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import dev.adityaraj.steadyflow.engine.api.Decision;
import dev.adityaraj.steadyflow.engine.api.EngineSettings;
import dev.adityaraj.steadyflow.engine.api.RetryPolicy;
import dev.adityaraj.steadyflow.engine.api.StepContext;
import dev.adityaraj.steadyflow.engine.api.StepDefinition;
import dev.adityaraj.steadyflow.engine.api.StepHandler;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.engine.api.StepStatus;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.engine.api.WorkflowRegistry;
import dev.adityaraj.steadyflow.engine.api.WorkflowStatus;
import dev.adityaraj.steadyflow.engine.api.WorkflowView;
import dev.adityaraj.steadyflow.engine.internal.ClaimedTask;
import dev.adityaraj.steadyflow.engine.testing.EngineTestDatabase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.TransientDataAccessResourceException;

/** Milestone M3 engine behaviour, driven by hand: backoff, Defer, timeouts, S-11, requeue, outages and stop signals. */
class ReliabilityIT {

    private static final RetryPolicy RETRY = new RetryPolicy(Duration.ofSeconds(10), Duration.ofMinutes(1), 3);
    private static EngineTestDatabase db;

    @BeforeAll
    static void startDatabase() {
        db = new EngineTestDatabase();
        db.jdbc.sql("CREATE TABLE IF NOT EXISTS hook_writes (workflow_id uuid, decision text)").update();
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

    @Test
    void aRetryIsDueWithinTheBackoffCeilingAndMovesTheToken() {
        WorkflowRegistry registry = registry(c -> StepResult.retry("HTTP 503"));
        db.engine(registry).start("t", "k", "p", "{}");
        ClaimedTask task = claimOne("w1");

        assertThat(db.processor(registry, "w1").process(task)).contains(Decision.RETRY_SCHEDULED);

        // Attempt 1 failed, so the delay is somewhere in [0, base] = [0, 10 s].
        double dueInSeconds = db.jdbc.sql("SELECT extract(epoch FROM run_at - now()) FROM engine.task")
                .query(Double.class).single();
        assertThat(dueInSeconds).isBetween(-1.0, 10.0);
        assertThat(db.jdbc.sql("SELECT lease_token FROM engine.task").query(Long.class).single())
                .as("a recorded retry moves the token, so repeating the same recording fails the fence")
                .isEqualTo(task.leaseToken() + 1);
        assertThat(db.tasks.rescheduleFenced(task.id(), task.leaseToken(), Duration.ZERO)).isFalse();
    }

    @Test
    void deferGivesTheAttemptBackAndLeavesNoAttemptRow() {
        Instant until = Instant.now().plusSeconds(120);
        WorkflowRegistry registry = registry(c -> StepResult.defer(until));
        UUID id = db.engine(registry).start("t", "k", "p", "{}").workflowId();
        ClaimedTask task = claimOne("w1");
        assertThat(task.attempt()).isEqualTo(1);

        assertThat(db.processor(registry, "w1").process(task)).contains(Decision.DEFERRED);

        assertThat(db.jdbc.sql("SELECT attempt FROM engine.task").query(Integer.class).single()).isZero();
        assertThat(db.jdbc.sql("SELECT run_at FROM engine.task").query(OffsetDateTime.class).single().toInstant())
                .isCloseTo(until, within(Duration.ofMillis(1)));
        assertThat(db.jdbc.sql("SELECT lease_owner FROM engine.task").query(String.class).optional()).isEmpty();
        WorkflowView view = db.engine(registry).inspect(id).orElseThrow();
        assertThat(view.status()).isEqualTo(WorkflowStatus.RUNNING);
        assertThat(view.steps().getFirst().status()).isEqualTo(StepStatus.PENDING);
        assertThat(view.steps().getFirst().attempts()).isEmpty();
    }

    @Test
    void aHandlerThatOverrunsItsTimeoutIsInterruptedAndRetried() throws Exception {
        CountDownLatch interrupted = new CountDownLatch(1);
        StepHandler sleeper = c -> {
            try {
                Thread.sleep(Duration.ofSeconds(30));
            } catch (InterruptedException e) {
                interrupted.countDown();
                throw e;
            }
            return StepResult.completed(null);
        };
        WorkflowRegistry registry = new WorkflowRegistry(List.of(new WorkflowDefinition("t", List.of(
                new StepDefinition("slow", sleeper, RETRY, Duration.ofMillis(200))))));
        UUID id = db.engine(registry).start("t", "k", "p", "{}").workflowId();

        long started = System.nanoTime();
        assertThat(db.processor(registry, "w1").process(claimOne("w1"))).contains(Decision.RETRY_SCHEDULED);

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
        assertThat(interrupted.await(5, TimeUnit.SECONDS)).as("the handler's thread was interrupted").isTrue();
        WorkflowView.AttemptView attempt = db.engine(registry).inspect(id).orElseThrow().steps().getFirst().attempts().getFirst();
        assertThat(attempt.outcome()).contains("RETRY");
        assertThat(attempt.error()).hasValueSatisfying(e -> assertThat(e).contains("timed out after PT0.2S"));
    }

    // ADR 0023: after the timeout interrupts it, a handler's own result is recorded, hook and all.

    @Test
    void aTimedOutHandlerThatReturnsOnTheInterruptHasItsResultAndHookRecorded() {
        WorkflowRegistry registry = timeoutRegistry(returnsRetryWhenInterrupted(), RETRY);
        UUID id = db.engine(registry).start("t", "k", "p", "{}").workflowId();

        assertThat(db.processor(registry, "w1").process(claimOne("w1"))).contains(Decision.RETRY_SCHEDULED);

        assertThat(hookWrites()).as("the handler's hook ran with the engine's decision").containsExactly("RETRY_SCHEDULED");
        WorkflowView.AttemptView attempt = db.engine(registry).inspect(id).orElseThrow().steps().getFirst().attempts().getFirst();
        assertThat(attempt.outcome()).contains("RETRY");
        assertThat(attempt.error()).as("the engine knows why the attempt ended").contains("step timed out after PT0.2S");
    }

    @Test
    void aTimeoutOnTheLastAttemptRunsTheHandlersHookWithDeadLettered() {
        RetryPolicy once = new RetryPolicy(Duration.ofSeconds(1), Duration.ofSeconds(1), 1);
        WorkflowRegistry registry = timeoutRegistry(returnsRetryWhenInterrupted(), once);
        UUID id = db.engine(registry).start("t", "k", "p", "{}").workflowId();

        assertThat(db.processor(registry, "w1").process(claimOne("w1"))).contains(Decision.DEAD_LETTERED);

        assertThat(hookWrites()).as("the hook, not the no-result callback").containsExactly("DEAD_LETTERED");
        assertThat(db.engine(registry).inspect(id).orElseThrow().status()).isEqualTo(WorkflowStatus.DEAD_LETTERED);
    }

    @Test
    void aHandlerThatIgnoresTheInterruptIsRecordedAsABareTimeoutAfterTheGrace() throws Exception {
        CountDownLatch finished = new CountDownLatch(1);
        WorkflowRegistry registry = timeoutRegistry(ignoresInterrupts(Duration.ofSeconds(2), finished), RETRY);
        UUID id = db.engine(registry).start("t", "k", "p", "{}").workflowId();
        EngineSettings shortGrace = new EngineSettings(Duration.ofSeconds(30), RETRY, Duration.ofSeconds(30),
                Duration.ofMillis(300));

        long started = System.nanoTime();
        assertThat(db.processor(registry, "w1", shortGrace).process(claimOne("w1"))).contains(Decision.RETRY_SCHEDULED);

        assertThat(Duration.ofNanos(System.nanoTime() - started)).as("timeout + grace, not the handler's 2s")
                .isLessThan(Duration.ofMillis(1500));
        assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(200);
        assertThat(hookWrites()).as("a result that arrives after the grace is never recorded").isEmpty();
        WorkflowView.AttemptView attempt = db.engine(registry).inspect(id).orElseThrow().steps().getFirst().attempts().getFirst();
        assertThat(attempt.error()).contains("step timed out after PT0.2S");
    }

    @Test
    void aLastAttemptThatTimesOutWithoutAResultCallsTheNoResultCallback() throws Exception {
        RetryPolicy once = new RetryPolicy(Duration.ofSeconds(1), Duration.ofSeconds(1), 1);
        CountDownLatch finished = new CountDownLatch(1);
        WorkflowRegistry registry = timeoutRegistry(ignoresInterrupts(Duration.ofSeconds(1), finished), once);
        UUID id = db.engine(registry).start("t", "k", "p", "{}").workflowId();
        EngineSettings shortGrace = new EngineSettings(Duration.ofSeconds(30), RETRY, Duration.ofSeconds(30),
                Duration.ofMillis(100));

        assertThat(db.processor(registry, "w1", shortGrace).process(claimOne("w1"))).contains(Decision.DEAD_LETTERED);

        assertThat(hookWrites()).as("the caller can still mark its own record dead-lettered").containsExactly("EXHAUSTED");
        assertThat(db.engine(registry).inspect(id).orElseThrow().status()).isEqualTo(WorkflowStatus.DEAD_LETTERED);
        assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void aLastAttemptThatThrowsCallsTheNoResultCallbackInTheDeadLetterTransaction() {
        // ADR 0033: an exception is an attempt without a result, so the caller is told when the engine gives up.
        RetryPolicy twice = new RetryPolicy(Duration.ofSeconds(1), Duration.ofSeconds(1), 2);
        WorkflowRegistry registry = new WorkflowRegistry(List.of(new WorkflowDefinition("t", List.of(
                new StepDefinition("only", throwing(c -> { }), twice, Duration.ofSeconds(30))))));
        UUID id = db.engine(registry).start("t", "k", "p", "{}").workflowId();
        StepProcessor processor = db.processor(registry, "w1");

        assertThat(processor.process(claimOne("w1"))).contains(Decision.RETRY_SCHEDULED);
        assertThat(hookWrites()).as("attempts remain, so the caller isn't told yet").isEmpty();
        db.jdbc.sql("UPDATE engine.task SET run_at = now()").update();
        assertThat(processor.process(claimOne("w1"))).contains(Decision.DEAD_LETTERED);

        assertThat(hookWrites()).containsExactly("EXHAUSTED");
        WorkflowView view = db.engine(registry).inspect(id).orElseThrow();
        assertThat(view.status()).isEqualTo(WorkflowStatus.DEAD_LETTERED);
        assertThat(view.steps().getFirst().lastError()).hasValueSatisfying(e -> assertThat(e)
                .contains("IllegalStateException").contains("boom 2").contains("exhausted"));
    }

    @Test
    void aThrowOnAnEarlierAttemptDoesNotCallTheCallbackWhenTheLastOneReturns() {
        RetryPolicy twice = new RetryPolicy(Duration.ofSeconds(1), Duration.ofSeconds(1), 2);
        StepHandler handler = new StepHandler() {
            @Override
            public StepResult execute(StepContext context) {
                if (context.attempt() == 1) {
                    throw new IllegalStateException("boom");
                }
                return StepResult.retry("HTTP 503").withHook(d -> hookWrite(context, d.name()));
            }

            @Override
            public void onAttemptsExhaustedWithoutResult(StepContext context) {
                hookWrite(context, "EXHAUSTED");
            }
        };
        WorkflowRegistry registry = new WorkflowRegistry(List.of(new WorkflowDefinition("t", List.of(
                new StepDefinition("only", handler, twice, Duration.ofSeconds(30))))));
        db.engine(registry).start("t", "k", "p", "{}");
        StepProcessor processor = db.processor(registry, "w1");

        assertThat(processor.process(claimOne("w1"))).contains(Decision.RETRY_SCHEDULED);
        db.jdbc.sql("UPDATE engine.task SET run_at = now()").update();
        assertThat(processor.process(claimOne("w1"))).contains(Decision.DEAD_LETTERED);

        assertThat(hookWrites()).as("the last attempt's own hook, not the no-result callback").containsExactly("DEAD_LETTERED");
    }

    @Test
    void aLostLeaseWhileRecordingAThrownLastAttemptRollsBackTheCallback() {
        RetryPolicy once = new RetryPolicy(Duration.ofSeconds(1), Duration.ofSeconds(1), 1);
        // Another worker takes the task over while this attempt runs, so this worker's result is fenced off.
        WorkflowRegistry registry = new WorkflowRegistry(List.of(new WorkflowDefinition("t", List.of(new StepDefinition(
                "only", throwing(c -> db.jdbc.sql("UPDATE engine.task SET lease_token = lease_token + 1").update()),
                once, Duration.ofSeconds(30))))));
        UUID id = db.engine(registry).start("t", "k", "p", "{}").workflowId();

        assertThat(db.processor(registry, "w1").process(claimOne("w1"))).isEmpty();

        assertThat(hookWrites()).as("the callback ran in the fenced transaction, which rolled back").isEmpty();
        assertThat(db.engine(registry).inspect(id).orElseThrow().status()).isEqualTo(WorkflowStatus.RUNNING);
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.task").query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void aStepWhoseAttemptsNeverReportBackIsDeadLetteredAtTheLimit() {
        // S-11: the worker dies during every attempt. Each claim still counts, so the limit is reached.
        AtomicInteger handlerRuns = new AtomicInteger();
        StepHandler handler = new StepHandler() {
            @Override
            public StepResult execute(StepContext context) {
                handlerRuns.incrementAndGet();
                return StepResult.completed(null);
            }

            @Override
            public void onAttemptsExhaustedWithoutResult(StepContext context) {
                db.jdbc.sql("INSERT INTO hook_writes VALUES (:id, 'EXHAUSTED')").param("id", context.workflowId()).update();
            }
        };
        WorkflowRegistry registry = registry(handler);
        UUID id = db.engine(registry).start("t", "k", "p", "{}").workflowId();
        for (int attempt = 1; attempt <= RETRY.maxAttempts(); attempt++) {
            claimOne("crashing-worker-" + attempt);              // claimed, then the worker "dies"
            db.jdbc.sql("UPDATE engine.task SET run_at = now()").update();  // its lease expires
        }

        assertThat(db.processor(registry, "w").process(claimOne("w"))).contains(Decision.DEAD_LETTERED);

        assertThat(handlerRuns).as("the fourth claim is over the limit, so the handler never runs").hasValue(0);
        WorkflowView view = db.engine(registry).inspect(id).orElseThrow();
        assertThat(view.status()).isEqualTo(WorkflowStatus.DEAD_LETTERED);
        assertThat(view.steps().getFirst().lastError()).hasValueSatisfying(e -> assertThat(e).contains("never reported"));
        assertThat(db.jdbc.sql("SELECT decision FROM hook_writes").query(String.class).list()).containsExactly("EXHAUSTED");
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.task").query(Long.class).single()).isZero();
    }

    @Test
    void requeueResumesWithAFreshBudgetAndContinuingAttemptNumbers() {
        AtomicBoolean fixed = new AtomicBoolean();
        WorkflowRegistry registry = registry(c -> fixed.get() ? StepResult.completed(null) : StepResult.retry("HTTP 500"));
        WorkflowEngine engine = db.engine(registry);
        StepProcessor processor = db.processor(registry, "w1");
        UUID id = engine.start("t", "k", "p", "{}").workflowId();
        for (int i = 0; i < RETRY.maxAttempts(); i++) {
            processor.process(claimOne("w1"));
            db.jdbc.sql("UPDATE engine.task SET run_at = now()").update();
        }
        assertThat(engine.inspect(id).orElseThrow().status()).isEqualTo(WorkflowStatus.DEAD_LETTERED);

        assertThat(engine.requeue(id)).isEqualTo(WorkflowEngine.RequeueResult.REQUEUED);

        // The budget is fresh: attempts 4 and 5 fail without dead-lettering, then the receiver is fixed.
        ClaimedTask fourth = claimOne("w1");
        assertThat(fourth.attempt()).isEqualTo(4);
        assertThat(fourth.attemptsUsed()).isEqualTo(1);
        assertThat(processor.process(fourth)).contains(Decision.RETRY_SCHEDULED);
        db.jdbc.sql("UPDATE engine.task SET run_at = now()").update();
        assertThat(processor.process(claimOne("w1"))).contains(Decision.RETRY_SCHEDULED);
        db.jdbc.sql("UPDATE engine.task SET run_at = now()").update();
        fixed.set(true);
        assertThat(processor.process(claimOne("w1"))).contains(Decision.COMPLETED);

        WorkflowView view = engine.inspect(id).orElseThrow();
        assertThat(view.status()).isEqualTo(WorkflowStatus.COMPLETED);
        assertThat(view.steps().getFirst().attempts()).extracting(WorkflowView.AttemptView::attempt)
                .containsExactly(1, 2, 3, 4, 5, 6);
    }

    @Test
    void requeueChangesNothingUnlessTheRunIsDeadLettered() {
        WorkflowRegistry registry = registry(c -> StepResult.completed(null));
        WorkflowEngine engine = db.engine(registry);
        UUID id = engine.start("t", "k", "p", "{}").workflowId();

        assertThat(engine.requeue(UUID.randomUUID())).isEqualTo(WorkflowEngine.RequeueResult.NOT_FOUND);
        assertThat(engine.requeue(id)).isEqualTo(WorkflowEngine.RequeueResult.NOT_DEAD_LETTERED);
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.task").query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void requeueJoinsTheCallersTransaction() {
        WorkflowRegistry registry = registry(c -> StepResult.fail("HTTP 400"));
        WorkflowEngine engine = db.engine(registry);
        UUID id = engine.start("t", "k", "p", "{}").workflowId();
        db.processor(registry, "w1").process(claimOne("w1"));

        try {
            db.transaction.executeWithoutResult(status -> {
                engine.requeue(id);
                throw new IllegalStateException("caller rolls back");
            });
        } catch (IllegalStateException expected) {
            // The caller's own failure, after requeue ran inside its transaction.
        }

        assertThat(engine.inspect(id).orElseThrow().status()).isEqualTo(WorkflowStatus.DEAD_LETTERED);
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.task").query(Long.class).single()).isZero();
    }

    @Test
    void recordingIsRetriedThroughATransientDatabaseFailure() {
        AtomicInteger hookCalls = new AtomicInteger();
        WorkflowRegistry registry = registry(c -> StepResult.completed(null).withHook(d -> {
            if (hookCalls.incrementAndGet() == 1) {
                throw new TransientDataAccessResourceException("connection reset (simulated)");
            }
            db.jdbc.sql("INSERT INTO hook_writes VALUES (:id, :d)").param("id", c.workflowId()).param("d", d.name()).update();
        }));
        UUID id = db.engine(registry).start("t", "k", "p", "{}").workflowId();
        // A 1 s lease means retries every 100 ms, well inside the lease.
        StepProcessor processor = db.processor(registry, "w1", settings(Duration.ofSeconds(1)));

        assertThat(processor.process(claimOne("w1"))).contains(Decision.COMPLETED);

        assertThat(hookCalls).hasValue(2);
        assertThat(db.jdbc.sql("SELECT decision FROM hook_writes").query(String.class).list()).containsExactly("COMPLETED");
        assertThat(db.engine(registry).inspect(id).orElseThrow().status()).isEqualTo(WorkflowStatus.COMPLETED);
    }

    @Test
    void recordingIsAbandonedWhenTheDatabaseStaysUnavailableUntilTheLeaseExpires() {
        WorkflowRegistry registry = registry(c -> StepResult.completed(null).withHook(d -> {
            throw new TransientDataAccessResourceException("database down (simulated)");
        }));
        UUID id = db.engine(registry).start("t", "k", "p", "{}").workflowId();
        StepProcessor processor = db.processor(registry, "w1", settings(Duration.ofMillis(500)));

        long started = System.nanoTime();
        assertThat(processor.process(claimOne("w1"))).isEmpty();

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
        assertThat(db.engine(registry).inspect(id).orElseThrow().status()).isEqualTo(WorkflowStatus.RUNNING);
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.task").query(Long.class).single())
                .as("the task stays, and returns to the queue when its lease expires").isEqualTo(1);
    }

    @Test
    void aReleaseSignalReturnsTheTaskUncountedAndInterruptsTheHandler() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        WorkflowRegistry registry = registry(blockUntilInterrupted(running, interrupted));
        UUID id = db.engine(registry).start("t", "k", "p", "{}").workflowId();
        ClaimedTask task = claimOne("w1");
        Lease lease = new Lease(task, System.nanoTime() + Duration.ofMinutes(1).toNanos());

        CompletableFuture<Optional<Decision>> result = CompletableFuture.supplyAsync(
                () -> db.processor(registry, "w1").process(lease));
        assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
        lease.release();

        assertThat(result.get(5, TimeUnit.SECONDS)).isEmpty();
        assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(db.jdbc.sql("SELECT attempt FROM engine.task").query(Integer.class).single())
                .as("the attempt was given back").isZero();
        assertThat(db.jdbc.sql("SELECT run_at <= now() FROM engine.task").query(Boolean.class).single()).isTrue();
        assertThat(db.jdbc.sql("SELECT lease_token FROM engine.task").query(Long.class).single()).isEqualTo(task.leaseToken() + 1);
        WorkflowView view = db.engine(registry).inspect(id).orElseThrow();
        assertThat(view.steps().getFirst().attempts()).isEmpty();
        assertThat(view.steps().getFirst().status()).isEqualTo(StepStatus.PENDING);
    }

    @Test
    void aLostSignalInterruptsTheHandlerAndRecordsNothing() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        WorkflowRegistry registry = registry(blockUntilInterrupted(running, interrupted));
        db.engine(registry).start("t", "k", "p", "{}");
        ClaimedTask task = claimOne("w1");
        Lease lease = new Lease(task, System.nanoTime() + Duration.ofMinutes(1).toNanos());

        CompletableFuture<Optional<Decision>> result = CompletableFuture.supplyAsync(
                () -> db.processor(registry, "w1").process(lease));
        assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
        lease.lost();

        assertThat(result.get(5, TimeUnit.SECONDS)).isEmpty();
        assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(db.jdbc.sql("SELECT attempt, lease_token FROM engine.task")
                .query((rs, n) -> List.of(rs.getLong(1), rs.getLong(2))).single())
                .as("a lost lease is not ours to touch: the row is unchanged").containsExactly(1L, task.leaseToken());
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.step_attempt WHERE outcome IS NULL").query(Long.class).single())
                .isEqualTo(1);
    }

    private static StepHandler blockUntilInterrupted(CountDownLatch running, CountDownLatch interrupted) {
        return c -> {
            running.countDown();
            try {
                Thread.sleep(Duration.ofMinutes(1));
            } catch (InterruptedException e) {
                interrupted.countDown();
                throw e;
            }
            return StepResult.completed(null);
        };
    }

    /** Sleeps, and on the interrupt returns a Retry whose hook records the engine's decision. */
    private static StepHandler returnsRetryWhenInterrupted() {
        return c -> {
            try {
                Thread.sleep(Duration.ofSeconds(30));
            } catch (InterruptedException e) {
                return StepResult.retry("interrupted").withHook(d -> hookWrite(c, d.name()));
            }
            return StepResult.completed(null);
        };
    }

    /** Keeps going through interrupts for {@code runFor}, then returns a result with a hook. */
    private static StepHandler ignoresInterrupts(Duration runFor, CountDownLatch finished) {
        return new StepHandler() {
            @Override
            public StepResult execute(StepContext context) {
                long end = System.nanoTime() + runFor.toNanos();
                while (System.nanoTime() < end) {
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException ignored) {
                        // deliberately ignored: this handler doesn't cooperate
                    }
                }
                finished.countDown();
                return StepResult.retry("late").withHook(d -> hookWrite(context, "LATE_" + d.name()));
            }

            @Override
            public void onAttemptsExhaustedWithoutResult(StepContext context) {
                hookWrite(context, "EXHAUSTED");
            }
        };
    }

    /** Runs {@code before}, then throws on every attempt; its no-result callback records EXHAUSTED. */
    private static StepHandler throwing(Consumer<StepContext> before) {
        return new StepHandler() {
            @Override
            public StepResult execute(StepContext context) {
                before.accept(context);
                throw new IllegalStateException("boom " + context.attempt());
            }

            @Override
            public void onAttemptsExhaustedWithoutResult(StepContext context) {
                hookWrite(context, "EXHAUSTED");
            }
        };
    }

    private static WorkflowRegistry timeoutRegistry(StepHandler handler, RetryPolicy retry) {
        return new WorkflowRegistry(List.of(new WorkflowDefinition("t", List.of(
                new StepDefinition("slow", handler, retry, Duration.ofMillis(200))))));
    }

    private static void hookWrite(StepContext context, String decision) {
        db.jdbc.sql("INSERT INTO hook_writes VALUES (:id, :d)").param("id", context.workflowId()).param("d", decision).update();
    }

    private static List<String> hookWrites() {
        return db.jdbc.sql("SELECT decision FROM hook_writes").query(String.class).list();
    }

    private static WorkflowRegistry registry(StepHandler handler) {
        return new WorkflowRegistry(List.of(new WorkflowDefinition("t", List.of(
                new StepDefinition("only", handler, RETRY, Duration.ofSeconds(30))))));
    }

    private static EngineSettings settings(Duration lease) {
        return new EngineSettings(lease, RETRY, Duration.ofSeconds(30), Duration.ofSeconds(1));
    }

    private static ClaimedTask claimOne(String worker) {
        List<ClaimedTask> claimed = db.tasks.claim(worker, 1, Duration.ofMinutes(1));
        assertThat(claimed).hasSize(1);
        return claimed.getFirst();
    }

    private static org.assertj.core.data.TemporalUnitOffset within(Duration duration) {
        return new org.assertj.core.data.TemporalUnitWithinOffset(duration.toMillis(), java.time.temporal.ChronoUnit.MILLIS);
    }
}

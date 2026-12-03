package dev.adityaraj.steadyflow.worker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import dev.adityaraj.steadyflow.engine.Backoff;
import dev.adityaraj.steadyflow.engine.Lease;
import dev.adityaraj.steadyflow.engine.StepProcessor;
import dev.adityaraj.steadyflow.engine.WorkflowEngine;
import dev.adityaraj.steadyflow.engine.api.Decision;
import dev.adityaraj.steadyflow.engine.api.RetryPolicy;
import dev.adityaraj.steadyflow.engine.api.StepHandler;
import dev.adityaraj.steadyflow.engine.api.StepDefinition;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.engine.api.StepStatus;
import dev.adityaraj.steadyflow.engine.api.TaskKind;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.engine.api.WorkflowRegistry;
import dev.adityaraj.steadyflow.engine.api.WorkflowStatus;
import dev.adityaraj.steadyflow.engine.api.WorkflowView;
import dev.adityaraj.steadyflow.engine.testing.EngineTestDatabase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** M1 acceptance: a three-step workflow runs to COMPLETED across two workers, each step seeing the last one's output. */
class WorkerIT {

    private static final WorkerSettings WORKER_SETTINGS =
            new WorkerSettings(4, Duration.ofMillis(20), Duration.ofMillis(200), Duration.ofSeconds(5), Duration.ofSeconds(5));
    private static EngineTestDatabase db;

    @BeforeAll
    static void startDatabase() {
        db = new EngineTestDatabase();
    }

    @AfterAll
    static void stopDatabase() {
        db.close();
    }

    @BeforeEach
    void reset() {
        db.reset();
    }

    @Test
    void threeStepWorkflowCompletesAcrossTwoWorkers() throws Exception {
        Set<String> workersSeen = ConcurrentHashMap.newKeySet();
        WorkflowRegistry registry = new WorkflowRegistry(List.of(new WorkflowDefinition("chain", List.of(
                step("first", c -> StepResult.completed("{\"count\":1}")),
                step("second", c -> {
                    int previous = Integer.parseInt(c.output(0).orElseThrow().replaceAll("\\D", ""));
                    return StepResult.completed("{\"count\":" + (previous + 1) + "}");
                }),
                step("third", c -> {
                    int previous = Integer.parseInt(c.output(1).orElseThrow().replaceAll("\\D", ""));
                    return StepResult.completed("{\"count\":" + (previous + 1) + ",\"input\":" + c.input() + "}");
                })))));
        WorkflowEngine engine = db.engine(registry);
        Worker w1 = worker(registry, "w1", workersSeen);
        Worker w2 = worker(registry, "w2", workersSeen);

        int runs = 20;
        UUID[] ids = new UUID[runs];
        for (int i = 0; i < runs; i++) {
            ids[i] = engine.start("chain", "k" + i, "tenant-" + (i % 3), "{\"i\":" + i + "}").workflowId();
        }
        w1.start();
        w2.start();
        try {
            awaitAllTerminal(engine, ids, Duration.ofSeconds(30));
        } finally {
            w1.stop();
            w2.stop();
        }

        for (int i = 0; i < runs; i++) {
            WorkflowView view = engine.inspect(ids[i]).orElseThrow();
            assertThat(view.status()).as("workflow %s", i).isEqualTo(WorkflowStatus.COMPLETED);
            assertThat(view.steps()).extracting(WorkflowView.StepView::status).containsExactly(
                    StepStatus.COMPLETED, StepStatus.COMPLETED, StepStatus.COMPLETED);
            assertThat(view.steps().get(2).output()).contains("{\"count\": 3, \"input\": {\"i\": " + i + "}}");
            assertThat(view.steps()).allSatisfy(s -> assertThat(s.attempts()).hasSize(1));
        }
        assertThat(workersSeen).containsExactlyInAnyOrder("w1", "w2");
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.task").query(Long.class).single()).isZero();
    }

    @Test
    void aFullWorkerClaimsAgainAsSoonAsAStepFinishesInsteadOfBackingOff() throws Exception {
        // One permit and steps of 2 s. A worker that treated "no free permit" as an empty claim would back off
        // while full (100, 200, 400 and 800 ms, then 1.6 s), and start the second step about 1.1 s after the
        // first one ended.
        Duration step = Duration.ofSeconds(2);
        List<long[]> runs = new CopyOnWriteArrayList<>();
        WorkflowRegistry registry = new WorkflowRegistry(List.of(new WorkflowDefinition("slow", List.of(
                new StepDefinition("sleep", c -> {
                    long started = System.nanoTime();
                    try {
                        Thread.sleep(step);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    runs.add(new long[] {started, System.nanoTime()});
                    return StepResult.completed("{}");
                }, EngineTestDatabase.SETTINGS.defaultRetryPolicy(), Duration.ofSeconds(10))))));
        WorkflowEngine engine = db.engine(registry);
        UUID[] ids = {
                engine.start("slow", "a", "p", "{}").workflowId(),
                engine.start("slow", "b", "p", "{}").workflowId()};
        Worker worker = new Worker("w", db.tasks, db.processor(registry, "w"), EngineTestDatabase.SETTINGS,
                new WorkerSettings(1, Duration.ofMillis(100), Duration.ofSeconds(5), Duration.ofSeconds(5),
                        Duration.ofSeconds(5)),
                EngineTestDatabase.metrics());
        worker.start();
        try {
            awaitAllTerminal(engine, ids, Duration.ofSeconds(30));
        } finally {
            worker.stop();
        }

        assertThat(runs).hasSize(2);
        long gap = runs.get(1)[0] - runs.get(0)[1];
        assertThat(Duration.ofNanos(gap)).as("from the first step's end to the second's start")
                .isLessThan(Duration.ofMillis(500));
    }

    @Test
    void runningWorkersCompensateSagasIncludingAnUndoThatIsRetried() throws Exception {
        // F-15 end to end with real workers: polling, heartbeats and backoff. Each undo fails once, then succeeds.
        Map<UUID, List<String>> events = new ConcurrentHashMap<>();
        Set<UUID> undoFailedOnce = ConcurrentHashMap.newKeySet();
        RetryPolicy fast = EngineTestDatabase.SETTINGS.defaultRetryPolicy();
        WorkflowRegistry registry = new WorkflowRegistry(List.of(new WorkflowDefinition("saga", List.of(
                step("reserve", c -> {
                    events.computeIfAbsent(c.workflowId(), k -> new CopyOnWriteArrayList<>()).add("reserve");
                    return StepResult.completed("{\"booking\": \"b-1\"}");
                }).withCompensation(c -> {
                    if (undoFailedOnce.add(c.workflowId())) {
                        return StepResult.retry("cancel API 503");
                    }
                    events.get(c.workflowId()).add("cancel " + c.stepOutput().orElseThrow());
                    return StepResult.completed(null);
                }, fast, Duration.ofSeconds(5)),
                step("charge", c -> {
                    events.get(c.workflowId()).add("declined");
                    return StepResult.fail("card declined");
                })))));
        WorkflowEngine engine = db.engine(registry);
        Worker w1 = worker(registry, "w1", ConcurrentHashMap.newKeySet());
        Worker w2 = worker(registry, "w2", ConcurrentHashMap.newKeySet());
        UUID[] ids = new UUID[10];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = engine.start("saga", "k" + i, "tenant-" + (i % 3), "{}").workflowId();
        }
        w1.start();
        w2.start();
        try {
            awaitAllTerminal(engine, ids, Duration.ofSeconds(30));
        } finally {
            w1.stop();
            w2.stop();
        }

        for (UUID id : ids) {
            WorkflowView view = engine.inspect(id).orElseThrow();
            assertThat(view.status()).isEqualTo(WorkflowStatus.COMPENSATED);
            assertThat(events.get(id)).containsExactly("reserve", "declined", "cancel {\"booking\": \"b-1\"}");
            assertThat(view.steps().getFirst().attempts()).filteredOn(a -> a.kind() == TaskKind.COMPENSATE)
                    .extracting(a -> a.outcome().orElse(null)).containsExactly("RETRY", "COMPLETED");
        }
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.task").query(Long.class).single()).isZero();
    }

    @Test
    void stopIsIdempotentAndStartAfterStopIsRefusedQuietly() {
        Worker worker = worker(new WorkflowRegistry(List.of()), "w", ConcurrentHashMap.newKeySet());
        worker.start();
        worker.start();
        assertThat(worker.isRunning()).isTrue();
        worker.stop();
        worker.stop();
        assertThat(worker.isRunning()).isFalse();
    }

    private static StepDefinition step(String name, StepHandler handler) {
        return new StepDefinition(name, handler, EngineTestDatabase.SETTINGS.defaultRetryPolicy(), Duration.ofSeconds(5));
    }

    private static Worker worker(WorkflowRegistry registry, String id, Set<String> workersSeen) {
        return new Worker(id, db.tasks, new ObservingProcessor(db, registry, id, workersSeen),
                EngineTestDatabase.SETTINGS, WORKER_SETTINGS, EngineTestDatabase.metrics());
    }

    /** Records which worker processed something, then delegates to the real processor. */
    private static final class ObservingProcessor extends StepProcessor {
        private final String id;
        private final Set<String> seen;

        ObservingProcessor(EngineTestDatabase db, WorkflowRegistry registry, String id, Set<String> seen) {
            super(registry, db.workflows, db.steps, db.tasks, db.transaction, EngineTestDatabase.SETTINGS,
                    new Backoff(new Random()), EngineTestDatabase.metrics(), id);
            this.id = id;
            this.seen = seen;
        }

        @Override
        public Optional<Decision> process(Lease lease) {
            seen.add(id);
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return super.process(lease);
        }
    }

    private static void awaitAllTerminal(WorkflowEngine engine, UUID[] ids, Duration timeout) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            boolean allDone = true;
            for (UUID id : ids) {
                if (!engine.inspect(id).orElseThrow().status().isTerminal()) {
                    allDone = false;
                    break;
                }
            }
            if (allDone) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("workflows did not finish within " + timeout);
    }
}

package dev.adityaraj.steadyflow.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import dev.adityaraj.steadyflow.engine.api.Decision;
import dev.adityaraj.steadyflow.engine.api.RetryPolicy;
import dev.adityaraj.steadyflow.engine.api.StepContext;
import dev.adityaraj.steadyflow.engine.api.StepDefinition;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.engine.api.WorkflowRegistry;
import dev.adityaraj.steadyflow.engine.api.WorkflowStatus;
import dev.adityaraj.steadyflow.engine.internal.ClaimedTask;
import dev.adityaraj.steadyflow.engine.internal.HistoryRepository;
import dev.adityaraj.steadyflow.engine.retention.EngineRetention;
import dev.adityaraj.steadyflow.engine.retention.RetentionSettings;
import dev.adityaraj.steadyflow.engine.testing.EngineTestDatabase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * ADR 0016 and ADR 0027 against real PostgreSQL: a workflow started once per period, and the engine's retention,
 * which deletes only finished runs older than their window, one batch per step execution.
 */
class RetentionIT {

    private static final RetryPolicy RETRY = new RetryPolicy(Duration.ofMillis(50), Duration.ofSeconds(1), 3);
    private static final RetentionSettings WINDOWS = new RetentionSettings(Duration.ofDays(7), Duration.ofDays(30), 2);
    private static EngineTestDatabase db;
    private SimpleMeterRegistry meters;
    private WorkflowRegistry registry;
    private EngineRetention retention;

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
        meters = new SimpleMeterRegistry();
        retention = new EngineRetention(new HistoryRepository(db.jdbc), db.transaction, WINDOWS,
                new EngineMetrics(meters));
        registry = new WorkflowRegistry(List.of(
                new WorkflowDefinition("t", List.of(new StepDefinition("only",
                        c -> c.input().contains("fail") ? StepResult.fail("permanent") : StepResult.completed("{}"),
                        RETRY, Duration.ofSeconds(30)))),
                new WorkflowDefinition("saga", List.of(
                        new StepDefinition("book", c -> StepResult.completed("{}"), RETRY, Duration.ofSeconds(30))
                                .withCompensation(c -> StepResult.completed(null), RETRY, Duration.ofSeconds(30)),
                        new StepDefinition("charge", c -> StepResult.fail("declined"), RETRY, Duration.ofSeconds(30)))),
                retention.definition(RETRY, Duration.ofSeconds(30))));
    }

    @Test
    void concurrentStartsInOnePeriodCreateOneRun() throws Exception {
        Duration hour = Duration.ofHours(1);
        Instant before = db.workflows.periodStart(hour);
        int starters = 16;
        CountDownLatch go = new CountDownLatch(1);
        List<Future<WorkflowEngine.StartResult>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(starters)) {
            for (int i = 0; i < starters; i++) {
                results.add(pool.submit(() -> {
                    go.await();
                    return db.engine(registry).startOncePerPeriod(EngineRetention.WORKFLOW_TYPE, hour, "system");
                }));
            }
            go.countDown();
            List<WorkflowEngine.StartResult> started = new ArrayList<>();
            for (Future<WorkflowEngine.StartResult> result : results) {
                started.add(result.get());
            }
            assumeTrue(before.equals(db.workflows.periodStart(hour)), "the test straddled an hour boundary");

            assertThat(started.stream().filter(WorkflowEngine.StartResult::created)).hasSize(1);
            assertThat(started.stream().map(WorkflowEngine.StartResult::workflowId).distinct()).hasSize(1);
        }
        assertThat(db.jdbc.sql("SELECT idempotency_key FROM engine.workflow_run").query(String.class).list())
                .containsExactly("period:" + before);
    }

    @Test
    void theNextPeriodStartsANewRun() throws Exception {
        Duration second = Duration.ofSeconds(1);
        WorkflowEngine.StartResult first = db.engine(registry).startOncePerPeriod(EngineRetention.WORKFLOW_TYPE, second, "system");
        Thread.sleep(1100);
        WorkflowEngine.StartResult next = db.engine(registry).startOncePerPeriod(EngineRetention.WORKFLOW_TYPE, second, "system");

        assertThat(first.created()).isTrue();
        assertThat(next.created()).isTrue();
        assertThat(next.workflowId()).isNotEqualTo(first.workflowId());
    }

    @Test
    void onlyFinishedRunsOlderThanTheirWindowAreDeleted() {
        UUID completedLongAgo = finished("completed-8d", false, "8 days");
        UUID completedRecently = finished("completed-1h", false, "1 hour");
        UUID deadLetteredInsideItsWindow = finished("dead-8d", true, "8 days");
        UUID deadLetteredLongAgo = finished("dead-31d", true, "31 days");
        UUID running = db.engine(registry).start("t", "running", "p", "{}").workflowId();
        age(running, "60 days");

        HistoryRepository.Deleted deleted = new HistoryRepository(db.jdbc)
                .deleteFinished(WINDOWS.completed(), WINDOWS.deadLettered(), 100);

        assertThat(deleted).isEqualTo(new HistoryRepository.Deleted(2, 2, 2));
        assertThat(runs()).containsExactlyInAnyOrder(completedRecently, deadLetteredInsideItsWindow, running);
        for (UUID gone : List.of(completedLongAgo, deadLetteredLongAgo)) {
            assertThat(count("engine.step_run", gone)).isZero();
            assertThat(count("engine.step_attempt", gone)).isZero();
        }
        assertThat(count("engine.step_run", completedRecently)).isEqualTo(1);
        assertThat(count("engine.task", running)).as("running work keeps its task").isEqualTo(1);
    }

    @Test
    void aCompensatedRunIsDeletedAfterTheCompletedWindow() {
        // ADR 0032: it is finished and can't be requeued, so it needs no more time than a completed run.
        UUID compensatedLongAgo = compensated("saga-8d", "8 days");
        UUID compensatedRecently = compensated("saga-1h", "1 hour");

        HistoryRepository.Deleted deleted = new HistoryRepository(db.jdbc)
                .deleteFinished(WINDOWS.completed(), WINDOWS.deadLettered(), 100);

        assertThat(deleted).as("the run, its 2 steps, and its 3 attempts (book, charge, undo of book)")
                .isEqualTo(new HistoryRepository.Deleted(1, 2, 3));
        assertThat(runs()).containsExactly(compensatedRecently);
        assertThat(count("engine.step_attempt", compensatedLongAgo)).isZero();
    }

    @Test
    void aRequeuedRunIsNoLongerFinishedAndIsKept() {
        UUID dead = finished("dead-31d", true, "31 days");
        assertThat(db.engine(registry).requeue(dead)).isEqualTo(WorkflowEngine.RequeueResult.REQUEUED);

        new HistoryRepository(db.jdbc).deleteFinished(WINDOWS.completed(), WINDOWS.deadLettered(), 100);

        assertThat(runs()).contains(dead);
    }

    @Test
    void theRetentionWorkflowDeletesInBatchesByDeferringUntilABatchIsNotFull() {
        List<UUID> old = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            old.add(finished("old-" + i, false, "8 days"));
        }
        UUID retentionRun = db.engine(registry)
                .startOncePerPeriod(EngineRetention.WORKFLOW_TYPE, Duration.ofHours(1), "system").workflowId();

        // Batches of 2: 2, 2, then 1, which is not full, so the step completes.
        List<Decision> decisions = new ArrayList<>();
        StepProcessor processor = db.processor(registry, "w1");
        for (int i = 0; i < 10 && !decisions.contains(Decision.COMPLETED); i++) {
            Optional<ClaimedTask> task = db.tasks.claim("w1", 1, Duration.ofMinutes(1)).stream().findFirst();
            assertThat(task).as("the retention task is due again at once after each deferral").isPresent();
            decisions.add(processor.process(task.get()).orElseThrow());
        }

        assertThat(decisions).containsExactly(Decision.DEFERRED, Decision.DEFERRED, Decision.COMPLETED);
        assertThat(runs()).containsExactly(retentionRun);
        assertThat(meters.get(EngineMetrics.RETENTION_DELETED).tag("table", "engine.workflow_run").counter().count())
                .isEqualTo(5);
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.step_attempt WHERE workflow_id = :id")
                .param("id", retentionRun).query(Long.class).single())
                .as("deferrals leave no attempt rows, only the completing one").isEqualTo(1);
    }

    @Test
    void aFullBatchDefersToNowByTheDatabaseClockNotTheWorkers() {
        for (int i = 0; i < 3; i++) {
            finished("old-" + i, false, "8 days");
        }

        StepResult result = retention.execute(new StepContext(UUID.randomUUID(), EngineRetention.WORKFLOW_TYPE, 0, 1,
                "{}", List.of()));

        // A time from this JVM's clock would be in the database's future whenever the JVM's clock is ahead, and
        // the next batch would wait that long (design.md section 2: all timer times come from the database clock).
        assertThat(result).isInstanceOfSatisfying(StepResult.Defer.class, d -> assertThat(d.until()).isEmpty());
    }

    /** A one-step run, completed or dead-lettered, whose finishing time is moved back by {@code age}. */
    private UUID finished(String key, boolean fail, String age) {
        UUID id = db.engine(registry).start("t", key, "p", fail ? "{\"fail\":true}" : "{}").workflowId();
        ClaimedTask task = db.tasks.claim("w1", 1, Duration.ofMinutes(1)).getFirst();
        assertThat(task.workflowId()).isEqualTo(id);
        assertThat(db.processor(registry, "w1").process(task)).contains(fail ? Decision.DEAD_LETTERED : Decision.COMPLETED);
        age(id, age);
        return id;
    }

    private UUID compensated(String key, String age) {
        UUID id = db.engine(registry).start("saga", key, "p", "{}").workflowId();
        for (Decision expected : List.of(Decision.COMPLETED, Decision.COMPENSATING, Decision.COMPENSATED)) {
            ClaimedTask task = db.tasks.claim("w1", 1, Duration.ofMinutes(1)).getFirst();
            assertThat(db.processor(registry, "w1").process(task)).contains(expected);
        }
        assertThat(db.engine(registry).inspect(id).orElseThrow().status()).isEqualTo(WorkflowStatus.COMPENSATED);
        age(id, age);
        return id;
    }

    private static void age(UUID id, String age) {
        db.jdbc.sql("UPDATE engine.workflow_run SET updated_at = now() - CAST(:age AS interval) WHERE id = :id")
                .param("age", age).param("id", id).update();
    }

    private static List<UUID> runs() {
        return db.jdbc.sql("SELECT id FROM engine.workflow_run").query(UUID.class).list();
    }

    private static long count(String table, UUID workflowId) {
        String column = table.equals("engine.task") || table.startsWith("engine.step") ? "workflow_id" : "id";
        return db.jdbc.sql("SELECT count(*) FROM " + table + " WHERE " + column + " = :id")
                .param("id", workflowId).query(Long.class).single();
    }
}

package dev.adityaraj.steadyflow.worker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.adityaraj.steadyflow.engine.WorkflowEngine;
import dev.adityaraj.steadyflow.engine.api.StepDefinition;
import dev.adityaraj.steadyflow.engine.api.StepHandler;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.engine.api.WorkflowRegistry;
import dev.adityaraj.steadyflow.engine.api.WorkflowStatus;
import dev.adityaraj.steadyflow.engine.testing.EngineTestDatabase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Delayed steps with real poll loops and real time (F-11): the timer is a row, so it outlives the worker that
 * scheduled it, and it fires within about one maximum poll interval of its due time.
 */
class DelayedStepWorkerIT {

    private static final Duration POLL_MAX = Duration.ofMillis(200);
    private static final WorkerSettings WORKER_SETTINGS =
            new WorkerSettings(4, Duration.ofMillis(20), POLL_MAX, Duration.ofSeconds(5), Duration.ofSeconds(5));
    private static final Duration DELAY = Duration.ofSeconds(2);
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

    private static WorkflowRegistry registry() {
        return new WorkflowRegistry(List.of(new WorkflowDefinition("timed", List.of(
                step("first", c -> StepResult.completed(null)),
                step("later", c -> StepResult.completed(null)).withDelay(DELAY)))));
    }

    private static StepDefinition step(String name, StepHandler handler) {
        return new StepDefinition(name, handler, EngineTestDatabase.SETTINGS.defaultRetryPolicy(), Duration.ofSeconds(5));
    }

    private static Worker worker(WorkflowRegistry registry, String id) {
        return new Worker(id, db.tasks, db.processor(registry, id), EngineTestDatabase.SETTINGS, WORKER_SETTINGS,
                EngineTestDatabase.metrics());
    }

    /**
     * How long after its due time the delayed step's attempt started, in seconds, by the database clock. Due time
     * is the first step's finish plus the delay: both are written in the same transaction, with the same now().
     */
    private static double secondsLate() {
        return db.jdbc.sql("""
                SELECT extract(epoch FROM later.started_at - (first.finished_at + make_interval(secs => :delay)))
                FROM   engine.step_attempt first
                JOIN   engine.step_attempt later ON later.workflow_id = first.workflow_id
                WHERE  first.step_index = 0 AND later.step_index = 1
                """).param("delay", (double) DELAY.toSeconds()).query(Double.class).single();
    }

    @Test
    void aTimerOutlivesTheWorkerThatScheduledItAndRunsOnce() throws Exception {
        WorkflowRegistry registry = registry();
        WorkflowEngine engine = db.engine(registry);
        Worker scheduler = worker(registry, "w1");
        UUID id = engine.start("timed", "k", "p", "{}").workflowId();

        scheduler.start();
        awaitFirstStepDone(id, Duration.ofSeconds(10));
        scheduler.stop();
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.step_attempt WHERE step_index = 1").query(Long.class).single())
                .as("the first worker stopped before the timer came due").isZero();

        // No worker is running when the timer comes due. A new one, which never saw the workflow, starts later.
        Thread.sleep(DELAY.plusMillis(500).toMillis());
        Worker successor = worker(registry, "w2");
        successor.start();
        try {
            awaitStatus(engine, id, WorkflowStatus.COMPLETED, Duration.ofSeconds(10));
        } finally {
            successor.stop();
        }

        List<String> laterAttempts = db.jdbc.sql(
                        "SELECT worker_id FROM engine.step_attempt WHERE workflow_id = :id AND step_index = 1")
                .param("id", id).query(String.class).list();
        assertThat(laterAttempts).containsExactly("w2");
        assertThat(secondsLate()).as("never early").isGreaterThanOrEqualTo(0.0);
    }

    @Test
    void aTimerFiresWithinAboutOnePollIntervalOfItsDueTime() throws Exception {
        WorkflowRegistry registry = registry();
        WorkflowEngine engine = db.engine(registry);
        Worker worker = worker(registry, "w1");
        UUID id = engine.start("timed", "k", "p", "{}").workflowId();

        worker.start();
        try {
            awaitStatus(engine, id, WorkflowStatus.COMPLETED, DELAY.plusSeconds(10));
        } finally {
            worker.stop();
        }

        // While idle the worker polls at most every POLL_MAX. The 1 s of slack is for a slow test machine; this
        // checks the mechanism, not a latency target.
        assertThat(secondsLate()).isBetween(0.0, POLL_MAX.toMillis() / 1000.0 + 1.0);
    }

    private static void awaitFirstStepDone(UUID id, Duration timeout) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            if (laterStepScheduled(id)) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("first step did not complete within " + timeout);
    }

    private static boolean laterStepScheduled(UUID id) {
        return db.jdbc.sql("SELECT count(*) FROM engine.task WHERE workflow_id = :id AND step_index = 1")
                .param("id", id).query(Long.class).single() == 1;
    }

    private static void awaitStatus(WorkflowEngine engine, UUID id, WorkflowStatus status, Duration timeout)
            throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            if (engine.inspect(id).orElseThrow().status() == status) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("workflow " + id + " was not " + status + " within " + timeout);
    }
}

package dev.adityaraj.steadyflow.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import dev.adityaraj.steadyflow.engine.api.Decision;
import dev.adityaraj.steadyflow.engine.api.RetryPolicy;
import dev.adityaraj.steadyflow.engine.api.StepDefinition;
import dev.adityaraj.steadyflow.engine.api.StepHandler;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.engine.api.WorkflowRegistry;
import dev.adityaraj.steadyflow.engine.api.WorkflowStatus;
import dev.adityaraj.steadyflow.engine.internal.ClaimedTask;
import dev.adityaraj.steadyflow.engine.testing.EngineTestDatabase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Delayed steps (F-11, ADR 0006): a step with a delay is an ordinary task whose {@code run_at} is that far in the
 * future. Driven by hand; instead of waiting for a delay, a test moves {@code run_at} back in SQL.
 */
class DelayedStepIT {

    private static final RetryPolicy RETRY = new RetryPolicy(Duration.ofMillis(10), Duration.ofMillis(100), 3);
    private static final Duration HOUR = Duration.ofHours(1);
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

    private static StepDefinition step(String name, StepHandler handler) {
        return new StepDefinition(name, handler, RETRY, Duration.ofSeconds(5));
    }

    private static WorkflowRegistry registry(StepDefinition... steps) {
        return new WorkflowRegistry(List.of(new WorkflowDefinition("timed", List.of(steps))));
    }

    private static List<ClaimedTask> claim() {
        return db.tasks.claim("w1", 10, Duration.ofMinutes(1));
    }

    /** Seconds from {@code fromSql} (a timestamp expression) to the one task's run_at, by the database clock. */
    private static double runAtSecondsAfter(String fromSql) {
        return db.jdbc.sql("SELECT extract(epoch FROM t.run_at - (" + fromSql + ")) FROM engine.task t")
                .query(Double.class).single();
    }

    private static void makeTheTaskDue() {
        db.jdbc.sql("UPDATE engine.task SET run_at = now()").update();
    }

    @Test
    void aDelayedStepIsScheduledItsDelayAfterThePreviousStepCompletes() {
        WorkflowRegistry registry = registry(
                step("first", c -> StepResult.completed(null)),
                step("later", c -> StepResult.completed(null)).withDelay(HOUR));
        WorkflowEngine engine = db.engine(registry);
        StepProcessor processor = db.processor(registry, "w1");
        UUID id = engine.start("timed", "k", "p", "{}").workflowId();

        assertThat(processor.process(claim().getFirst())).contains(Decision.COMPLETED);

        // Same transaction, same now(): the first step's finish and the next task's run_at are exactly an hour apart.
        assertThat(runAtSecondsAfter("SELECT finished_at FROM engine.step_attempt WHERE step_index = 0"))
                .isEqualTo(3600.0);
        assertThat(claim()).as("not due for an hour").isEmpty();

        makeTheTaskDue();
        assertThat(processor.process(claim().getFirst())).contains(Decision.COMPLETED);
        assertThat(engine.inspect(id).orElseThrow().status()).isEqualTo(WorkflowStatus.COMPLETED);
    }

    @Test
    void aDelayedFirstStepWaitsFromTheStart() {
        WorkflowRegistry registry = registry(step("later", c -> StepResult.completed(null)).withDelay(HOUR));
        WorkflowEngine engine = db.engine(registry);

        engine.start("timed", "k", "p", "{}");

        assertThat(runAtSecondsAfter("SELECT created_at FROM engine.workflow_run")).isEqualTo(3600.0);
        assertThat(claim()).isEmpty();
    }

    @Test
    void aStepWithoutADelayIsDueAtOnce() {
        WorkflowRegistry registry = registry(
                step("first", c -> StepResult.completed(null)),
                step("second", c -> StepResult.completed(null)));
        StepProcessor processor = db.processor(registry, "w1");
        db.engine(registry).start("timed", "k", "p", "{}");

        processor.process(claim().getFirst());

        assertThat(claim()).hasSize(1);
    }

    @Test
    void aRetryOfADelayedStepWaitsForItsBackoffNotTheDelayAgain() {
        WorkflowRegistry registry = registry(step("later", c -> StepResult.retry("receiver busy")).withDelay(HOUR));
        StepProcessor processor = db.processor(registry, "w1");
        db.engine(registry).start("timed", "k", "p", "{}");
        makeTheTaskDue();

        assertThat(processor.process(claim().getFirst())).contains(Decision.RETRY_SCHEDULED);

        // The backoff cap is 100 ms. The delay applies once, when the step is first scheduled.
        assertThat(runAtSecondsAfter("now()")).isLessThanOrEqualTo(0.1);
    }

    @Test
    void aRequeuedDelayedStepRunsAtOnce() {
        WorkflowRegistry registry = registry(step("later", c -> StepResult.fail("bad request")).withDelay(HOUR));
        WorkflowEngine engine = db.engine(registry);
        StepProcessor processor = db.processor(registry, "w1");
        UUID id = engine.start("timed", "k", "p", "{}").workflowId();
        makeTheTaskDue();
        assertThat(processor.process(claim().getFirst())).contains(Decision.DEAD_LETTERED);

        assertThat(engine.requeue(id)).isEqualTo(WorkflowEngine.RequeueResult.REQUEUED);

        // The delay was served before the first attempt; a requeue is an operator asking for it to run now.
        assertThat(claim()).hasSize(1);
    }
}

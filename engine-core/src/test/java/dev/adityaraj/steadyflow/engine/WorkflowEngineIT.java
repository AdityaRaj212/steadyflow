package dev.adityaraj.steadyflow.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import dev.adityaraj.steadyflow.engine.api.Decision;
import dev.adityaraj.steadyflow.engine.api.RetryPolicy;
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

/** Start, step execution, fencing and completion hooks, driven by hand (no poll loop). */
class WorkflowEngineIT {

    private static final RetryPolicy RETRY = new RetryPolicy(Duration.ofMillis(10), Duration.ofSeconds(1), 2);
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

    private static WorkflowRegistry registry(String type, StepHandler... handlers) {
        List<StepDefinition> steps = new ArrayList<>();
        for (int i = 0; i < handlers.length; i++) {
            steps.add(new StepDefinition("step" + i, handlers[i], RETRY, Duration.ofSeconds(5)));
        }
        return new WorkflowRegistry(List.of(new WorkflowDefinition(type, steps)));
    }

    private static ClaimedTask claimOne(String worker) {
        List<ClaimedTask> claimed = db.tasks.claim(worker, 1, Duration.ofMinutes(1));
        assertThat(claimed).hasSize(1);
        return claimed.getFirst();
    }

    @Test
    void startingTwiceWithOneKeyCreatesOneRun() {
        WorkflowRegistry registry = registry("order", c -> StepResult.completed(null));
        WorkflowEngine engine = db.engine(registry);

        WorkflowEngine.StartResult first = engine.start("order", "key-1", "tenant-a", "{\"n\":1}");
        WorkflowEngine.StartResult second = engine.start("order", "key-1", "tenant-a", "{\"n\":2}");
        WorkflowEngine.StartResult other = engine.start("order", "key-2", "tenant-a", "{}");

        assertThat(first.created()).isTrue();
        assertThat(second.created()).isFalse();
        assertThat(second.workflowId()).isEqualTo(first.workflowId());
        assertThat(other.workflowId()).isNotEqualTo(first.workflowId());
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.task").query(Long.class).single()).isEqualTo(2);
        WorkflowView view = engine.inspect(first.workflowId()).orElseThrow();
        assertThat(view.status()).isEqualTo(WorkflowStatus.RUNNING);
        assertThat(view.steps()).singleElement().satisfies(s -> assertThat(s.status()).isEqualTo(StepStatus.PENDING));
    }

    @Test
    void startRejectsInputThatIsNotJson() {
        WorkflowEngine engine = db.engine(registry("order", c -> StepResult.completed(null)));
        assertThatThrownBy(() -> engine.start("order", "k", "p", "not json"))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.workflow_run").query(Long.class).single()).isZero();
    }

    @Test
    void startJoinsTheCallersTransaction() {
        WorkflowEngine engine = db.engine(registry("order", c -> StepResult.completed(null)));
        assertThatThrownBy(() -> db.transaction.executeWithoutResult(status -> {
            engine.start("order", "k", "p", "{}");
            throw new IllegalStateException("caller rolls back");
        })).hasMessage("caller rolls back");
        // The run and its first task vanished with the caller's rollback: the task table is the outbox.
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.workflow_run").query(Long.class).single()).isZero();
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.task").query(Long.class).single()).isZero();
    }

    @Test
    void completedStepsChainOutputsAndFinishTheWorkflow() {
        WorkflowRegistry registry = registry("sum",
                c -> StepResult.completed("{\"a\":1}"),
                c -> StepResult.completed("{\"b\":2,\"saw\":" + c.output(0).orElseThrow() + "}"),
                c -> {
                    assertThat(c.previousOutputs()).containsExactly(Optional.of("{\"a\": 1}"), Optional.of("{\"b\": 2, \"saw\": {\"a\": 1}}"));
                    return StepResult.completed(null);
                });
        WorkflowEngine engine = db.engine(registry);
        StepProcessor processor = db.processor(registry, "w1");
        UUID id = engine.start("sum", "k", "p", "{}").workflowId();

        assertThat(processor.process(claimOne("w1"))).contains(Decision.COMPLETED);
        assertThat(processor.process(claimOne("w1"))).contains(Decision.COMPLETED);
        assertThat(processor.process(claimOne("w1"))).contains(Decision.COMPLETED);

        WorkflowView view = engine.inspect(id).orElseThrow();
        assertThat(view.status()).isEqualTo(WorkflowStatus.COMPLETED);
        assertThat(view.currentStep()).isEqualTo(2);
        assertThat(view.steps()).extracting(WorkflowView.StepView::status).containsOnly(StepStatus.COMPLETED);
        assertThat(view.steps().get(2).output()).isEmpty();
        assertThat(view.steps()).allSatisfy(s -> assertThat(s.attempts()).singleElement()
                .satisfies(a -> {
                    assertThat(a.outcome()).contains("COMPLETED");
                    assertThat(a.workerId()).isEqualTo("w1");
                    assertThat(a.finishedAt()).isPresent();
                }));
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.task").query(Long.class).single()).isZero();
    }

    @Test
    void staleLeaseResultIsDiscardedAndItsHookRolledBack() {
        WorkflowRegistry registry = registry("fenced", c -> StepResult.completed("{\"by\":\"" + c.attempt() + "\"}")
                .withHook(decision -> db.jdbc.sql("INSERT INTO hook_writes VALUES (:id, :d)")
                        .param("id", c.workflowId()).param("d", decision.name()).update()));
        WorkflowEngine engine = db.engine(registry);
        UUID id = engine.start("fenced", "k", "p", "{}").workflowId();

        // Worker 1 claims and runs the step, but stalls before recording. Its lease expires and worker 2 takes over.
        ClaimedTask stale = claimOne("w1");
        db.jdbc.sql("UPDATE engine.task SET run_at = now()").update();
        ClaimedTask fresh = claimOne("w2");
        assertThat(fresh.leaseToken()).isEqualTo(stale.leaseToken() + 1);

        assertThat(db.processor(registry, "w1").process(stale)).isEmpty();

        assertThat(db.jdbc.sql("SELECT count(*) FROM hook_writes").query(Long.class).single()).isZero();
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.step_attempt").query(Long.class).single())
                .as("the stale worker's attempt row was never inserted: T2 is fenced too").isZero();
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.task").query(Long.class).single()).isEqualTo(1);

        assertThat(db.processor(registry, "w2").process(fresh)).contains(Decision.COMPLETED);
        WorkflowView view = engine.inspect(id).orElseThrow();
        assertThat(view.status()).isEqualTo(WorkflowStatus.COMPLETED);
        assertThat(view.steps().getFirst().output()).contains("{\"by\": \"2\"}");
        assertThat(db.jdbc.sql("SELECT decision FROM hook_writes").query(String.class).list()).containsExactly("COMPLETED");
    }

    @Test
    void stalePostHandlerResultIsDiscardedWhenTheLeaseMovedDuringTheHandler() {
        AtomicInteger runs = new AtomicInteger();
        WorkflowRegistry registry = registry("fenced", c -> {
            if (runs.incrementAndGet() == 1) {
                // Simulate a stall long enough for the lease to expire and another worker to claim.
                db.jdbc.sql("UPDATE engine.task SET run_at = now()").update();
                claimOne("w2");
            }
            return StepResult.completed(null).withHook(d -> db.jdbc.sql("INSERT INTO hook_writes VALUES (:id, :d)")
                    .param("id", c.workflowId()).param("d", d.name()).update());
        });
        db.engine(registry).start("fenced", "k", "p", "{}");

        assertThat(db.processor(registry, "w1").process(claimOne("w1"))).isEmpty();

        assertThat(db.jdbc.sql("SELECT count(*) FROM hook_writes").query(Long.class).single()).isZero();
        assertThat(db.jdbc.sql("SELECT status FROM engine.workflow_run").query(String.class).single()).isEqualTo("RUNNING");
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.step_attempt WHERE attempt = 1 AND outcome IS NULL")
                .query(Long.class).single())
                .as("the stalled attempt's row stays with an unknown outcome").isEqualTo(1);
    }

    @Test
    void exceptionsRetryUntilAttemptsAreExhaustedThenDeadLetter() {
        WorkflowRegistry registry = registry("boom", c -> {
            throw new IllegalStateException("kaboom " + c.attempt());
        });
        WorkflowEngine engine = db.engine(registry);
        StepProcessor processor = db.processor(registry, "w1");
        UUID id = engine.start("boom", "k", "p", "{}").workflowId();

        assertThat(processor.process(claimOne("w1"))).contains(Decision.RETRY_SCHEDULED);
        assertThat(db.jdbc.sql("SELECT lease_owner FROM engine.task").query(String.class).optional()).isEmpty();
        db.jdbc.sql("UPDATE engine.task SET run_at = now()").update();  // skip the retry delay
        assertThat(processor.process(claimOne("w1"))).contains(Decision.DEAD_LETTERED);

        WorkflowView view = engine.inspect(id).orElseThrow();
        assertThat(view.status()).isEqualTo(WorkflowStatus.DEAD_LETTERED);
        WorkflowView.StepView step = view.steps().getFirst();
        assertThat(step.status()).isEqualTo(StepStatus.FAILED);
        assertThat(step.lastError()).hasValueSatisfying(e -> assertThat(e).contains("kaboom 2").contains("exhausted"));
        assertThat(step.attempts()).extracting(a -> a.outcome().orElseThrow()).containsExactly("RETRY", "RETRY");
        assertThat(db.jdbc.sql("SELECT count(*) FROM engine.task").query(Long.class).single()).isZero();
    }

    @Test
    void deferNowIsDueAtOnceByTheDatabaseClock() {
        // Counted by hand: a Defer gives its attempt back, so the second claim is attempt 1 again.
        AtomicInteger calls = new AtomicInteger();
        WorkflowRegistry registry = registry("again",
                c -> calls.incrementAndGet() == 1 ? StepResult.deferNow() : StepResult.completed(null));
        db.engine(registry).start("again", "k", "p", "{}");
        StepProcessor processor = db.processor(registry, "w1");

        assertThat(processor.process(claimOne("w1"))).contains(Decision.DEFERRED);

        assertThat(db.jdbc.sql("SELECT run_at <= now() FROM engine.task").query(Boolean.class).single()).isTrue();
        assertThat(processor.process(claimOne("w1"))).contains(Decision.COMPLETED);
    }

    @Test
    void inspectOfAnUnknownWorkflowIsEmpty() {
        WorkflowEngine engine = db.engine(registry("order", c -> StepResult.completed(null)));
        assertThat(engine.inspect(UUID.randomUUID())).isEmpty();
    }

    @Test
    void inspectShowsHeaderStepsAndAttemptsGroupedAndOrdered() {
        AtomicInteger step0Runs = new AtomicInteger();
        List<WorkflowView> seenMidStep = new ArrayList<>();
        WorkflowEngine[] engineRef = new WorkflowEngine[1];
        WorkflowRegistry registry = registry("inspect",
                c -> {
                    if (step0Runs.incrementAndGet() == 1) {
                        throw new IllegalStateException("first try fails");
                    }
                    return StepResult.completed("{\"step\":0}");
                },
                c -> {
                    // Look at the run from inside the handler: T2 has committed, T3 has not started.
                    seenMidStep.add(engineRef[0].inspect(c.workflowId()).orElseThrow());
                    return StepResult.completed(null);
                });
        WorkflowEngine engine = db.engine(registry);
        engineRef[0] = engine;
        UUID id = engine.start("inspect", "key-9", "tenant-x", "{}").workflowId();

        assertThat(db.processor(registry, "w1").process(claimOne("w1"))).contains(Decision.RETRY_SCHEDULED);
        db.jdbc.sql("UPDATE engine.task SET run_at = now()").update();  // skip the retry delay
        assertThat(db.processor(registry, "w2").process(claimOne("w2"))).contains(Decision.COMPLETED);
        assertThat(db.processor(registry, "w1").process(claimOne("w1"))).contains(Decision.COMPLETED);

        // Mid-step view: step 1 is running and its only attempt has no outcome yet.
        WorkflowView mid = seenMidStep.getFirst();
        assertThat(mid.status()).isEqualTo(WorkflowStatus.RUNNING);
        assertThat(mid.currentStep()).isEqualTo(1);
        assertThat(mid.steps()).extracting(WorkflowView.StepView::status)
                .containsExactly(StepStatus.COMPLETED, StepStatus.RUNNING);
        assertThat(mid.steps().get(1).attempts()).singleElement().satisfies(a -> {
            assertThat(a.workerId()).isEqualTo("w1");
            assertThat(a.outcome()).isEmpty();
            assertThat(a.finishedAt()).isEmpty();
        });

        // Final view: header fields, steps in index order, each step's own attempts in attempt order.
        WorkflowView view = engine.inspect(id).orElseThrow();
        assertThat(view.id()).isEqualTo(id);
        assertThat(view.workflowType()).isEqualTo("inspect");
        assertThat(view.idempotencyKey()).isEqualTo("key-9");
        assertThat(view.partitionKey()).isEqualTo("tenant-x");
        assertThat(view.createdAt()).isNotNull();
        assertThat(view.status()).isEqualTo(WorkflowStatus.COMPLETED);
        assertThat(view.steps()).extracting(WorkflowView.StepView::stepIndex).containsExactly(0, 1);

        WorkflowView.StepView step0 = view.steps().get(0);
        assertThat(step0.output()).contains("{\"step\": 0}");
        assertThat(step0.attempts()).extracting(WorkflowView.AttemptView::attempt).containsExactly(1, 2);
        assertThat(step0.attempts()).extracting(WorkflowView.AttemptView::workerId).containsExactly("w1", "w2");
        assertThat(step0.attempts()).extracting(a -> a.outcome().orElseThrow()).containsExactly("RETRY", "COMPLETED");
        assertThat(step0.attempts().get(0).error()).hasValueSatisfying(e -> assertThat(e).contains("first try fails"));
        assertThat(step0.attempts().get(1).error()).isEmpty();
        assertThat(step0.attempts()).allSatisfy(a -> {
            assertThat(a.finishedAt()).isPresent();
            assertThat(a.finishedAt().orElseThrow()).isAfterOrEqualTo(a.startedAt());
        });

        assertThat(view.steps().get(1).attempts()).singleElement().satisfies(a -> {
            assertThat(a.attempt()).isEqualTo(1);
            assertThat(a.outcome()).contains("COMPLETED");
        });
    }

    @Test
    void failDeadLettersAtOnceAndRunsTheHook() {
        WorkflowRegistry registry = registry("bad", c -> StepResult.fail("HTTP 400")
                .withHook(d -> db.jdbc.sql("INSERT INTO hook_writes VALUES (:id, :d)")
                        .param("id", c.workflowId()).param("d", d.name()).update()));
        db.engine(registry).start("bad", "k", "p", "{}");

        assertThat(db.processor(registry, "w1").process(claimOne("w1"))).contains(Decision.DEAD_LETTERED);

        assertThat(db.jdbc.sql("SELECT decision FROM hook_writes").query(String.class).list()).containsExactly("DEAD_LETTERED");
        assertThat(db.jdbc.sql("SELECT status FROM engine.workflow_run").query(String.class).single()).isEqualTo("DEAD_LETTERED");
    }
}

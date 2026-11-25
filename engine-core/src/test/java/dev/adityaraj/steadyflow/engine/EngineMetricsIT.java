package dev.adityaraj.steadyflow.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

import dev.adityaraj.steadyflow.engine.api.EngineSettings;
import dev.adityaraj.steadyflow.engine.api.RetryPolicy;
import dev.adityaraj.steadyflow.engine.api.StepDefinition;
import dev.adityaraj.steadyflow.engine.api.StepHandler;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.engine.api.WorkflowRegistry;
import dev.adityaraj.steadyflow.engine.api.WorkflowStatus;
import dev.adityaraj.steadyflow.engine.internal.ClaimedTask;
import dev.adityaraj.steadyflow.engine.testing.EngineTestDatabase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.TransientDataAccessResourceException;

/**
 * The engine's meters (ADR 0026) against real PostgreSQL: a result is counted once, and only if it committed; a
 * claim reports how overdue its task was and whether it took over an expired lease; the queue queries behind the
 * gauges see due tasks only.
 */
class EngineMetricsIT {

    private static final RetryPolicy RETRY = new RetryPolicy(Duration.ofSeconds(10), Duration.ofMinutes(1), 3);
    private static EngineTestDatabase db;
    private SimpleMeterRegistry registry;
    private EngineMetrics metrics;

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
        registry = new SimpleMeterRegistry();
        metrics = new EngineMetrics(registry);
    }

    @Test
    void eachRecordedDecisionIsCountedOnce() {
        WorkflowRegistry workflows = registry(c -> {
            String wanted = c.input();
            if (wanted.contains("retry")) {
                return StepResult.retry("HTTP 503");
            }
            if (wanted.contains("defer")) {
                return StepResult.defer(Instant.now().plusSeconds(60));
            }
            if (wanted.contains("fail")) {
                return StepResult.fail("permanent");
            }
            return StepResult.completed(null);
        });
        StepProcessor processor = db.processor(workflows, "w1", settings(Duration.ofMinutes(1)), metrics);
        for (String wanted : List.of("complete", "retry", "defer", "fail")) {
            db.engine(workflows).start("t", wanted, "p", "{\"want\":\"" + wanted + "\"}");
            processor.process(claimOne("w1"));
        }

        assertThat(count(EngineMetrics.COMPLETED)).isEqualTo(1);
        assertThat(count(EngineMetrics.RETRIED)).isEqualTo(1);
        assertThat(count(EngineMetrics.DEFERRED)).isEqualTo(1);
        assertThat(count(EngineMetrics.DEAD_LETTERED)).isEqualTo(1);
        assertThat(leaseLost()).isZero();
    }

    @Test
    void aResultTheFenceRejectsIsCountedAsALostLeaseNotAsCompleted() {
        // S-2 by hand: while the handler runs, its lease expires and another worker claims the task.
        WorkflowRegistry workflows = registry(c -> {
            expireLeases();
            assertThat(db.tasks.claim("other", 1, Duration.ofMinutes(1))).hasSize(1);
            return StepResult.completed(null);
        });
        db.engine(workflows).start("t", "k", "p", "{}");

        assertThat(db.processor(workflows, "w1", settings(Duration.ofMinutes(1)), metrics).process(claimOne("w1"))).isEmpty();

        assertThat(count(EngineMetrics.COMPLETED)).as("the result was rolled back, so it is not counted").isZero();
        assertThat(registry.get(EngineMetrics.LEASE_LOST).tag("stage", "record").counter().count()).isEqualTo(1);
        assertThat(leaseLost()).isEqualTo(1);
    }

    @Test
    void aLeaseLostBeforeTheStepRanIsCountedAtStart() {
        WorkflowRegistry workflows = registry(c -> StepResult.completed(null));
        db.engine(workflows).start("t", "k", "p", "{}");
        ClaimedTask stale = claimOne("w1");
        expireLeases();
        claimOne("other");

        assertThat(db.processor(workflows, "w1", settings(Duration.ofMinutes(1)), metrics).process(stale)).isEmpty();

        assertThat(registry.get(EngineMetrics.LEASE_LOST).tag("stage", "start").counter().count()).isEqualTo(1);
        assertThat(count(EngineMetrics.COMPLETED)).isZero();
    }

    @Test
    void aResultAbandonedDuringAnOutageIsCountedNowhere() {
        WorkflowRegistry workflows = registry(c -> StepResult.completed(null).withHook(d -> {
            throw new TransientDataAccessResourceException("database down (simulated)");
        }));
        db.engine(workflows).start("t", "k", "p", "{}");

        assertThat(db.processor(workflows, "w1", settings(Duration.ofMillis(500)), metrics).process(claimOne("w1"))).isEmpty();

        assertThat(count(EngineMetrics.COMPLETED)).isZero();
        assertThat(leaseLost()).as("nothing was rejected yet: the next claim will find the lease expired").isZero();
    }

    @Test
    void aClaimReportsHowOverdueItsTaskWasAndWhetherItTookOverAnExpiredLease() {
        WorkflowRegistry workflows = registry(c -> StepResult.defer(Instant.now().minusSeconds(1)));
        db.engine(workflows).start("t", "k", "p", "{}");
        db.jdbc.sql("UPDATE engine.task SET run_at = now() - interval '3 seconds'").update();

        ClaimedTask first = claimOne("crashed");
        assertThat(first.overdue().toMillis() / 1000.0).isCloseTo(3.0, within(1.0));
        assertThat(first.tookOverLease()).as("a new task had no owner").isFalse();

        expireLeases();
        ClaimedTask second = claimOne("w1");
        assertThat(second.tookOverLease()).as("the crashed worker's lease ran out").isTrue();

        // A Defer gives the task back, clearing its owner, so the next claim is not a recovery.
        db.processor(workflows, "w1", settings(Duration.ofMinutes(1)), metrics).process(second);
        ClaimedTask third = claimOne("w1");
        assertThat(third.tookOverLease()).isFalse();

        List.of(first, second, third).forEach(metrics::claimed);
        assertThat(count(EngineMetrics.CLAIMED)).isEqualTo(3);
        assertThat(count(EngineMetrics.LEASE_EXPIRED)).isEqualTo(1);
        assertThat(registry.get(EngineMetrics.LATENESS).timer().count()).isEqualTo(3);
        assertThat(registry.get(EngineMetrics.LATENESS).timer().max(TimeUnit.SECONDS)).isCloseTo(3.0, within(1.0));
    }

    @Test
    void theQueueQueriesSeeOnlyDueTasksAndDeadLetteredRuns() {
        assertThat(db.tasks.oldestDueAge()).as("empty queue").isZero();
        assertThat(db.workflows.countByStatus(WorkflowStatus.DEAD_LETTERED)).isZero();

        WorkflowRegistry workflows = registry(c -> StepResult.fail("permanent"));
        db.engine(workflows).start("t", "a", "p", "{}");
        db.engine(workflows).start("t", "b", "p", "{}");
        db.jdbc.sql("UPDATE engine.task SET run_at = now() - interval '5 seconds'").update();
        assertThat(db.tasks.oldestDueAge().toMillis() / 1000.0).isCloseTo(5.0, within(1.0));

        ClaimedTask leased = claimOne("w1");
        claimOne("w1");
        assertThat(db.tasks.oldestDueAge()).as("tasks in flight are not due until their lease runs out").isZero();

        db.processor(workflows, "w1", settings(Duration.ofMinutes(1)), metrics).process(leased);
        assertThat(db.workflows.countByStatus(WorkflowStatus.DEAD_LETTERED)).isEqualTo(1);

        metrics.queue(Duration.ofMillis(2500), 1);
        assertThat(registry.get(EngineMetrics.OLDEST_DUE_AGE).timeGauge().value(TimeUnit.SECONDS)).isEqualTo(2.5);
        assertThat(registry.get(EngineMetrics.DLQ_SIZE).gauge().value()).isEqualTo(1.0);
        metrics.queueUnknown();
        assertThat(registry.get(EngineMetrics.DLQ_SIZE).gauge().value()).isNaN();
    }

    private double count(String name) {
        return registry.get(name).counter().count();
    }

    private double leaseLost() {
        return registry.get(EngineMetrics.LEASE_LOST).counters().stream().mapToDouble(c -> c.count()).sum();
    }

    private static void expireLeases() {
        db.jdbc.sql("UPDATE engine.task SET run_at = now() - interval '1 second'").update();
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
}

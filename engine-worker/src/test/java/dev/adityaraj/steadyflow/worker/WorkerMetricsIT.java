package dev.adityaraj.steadyflow.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import dev.adityaraj.steadyflow.engine.EngineMetrics;
import dev.adityaraj.steadyflow.engine.api.EngineSettings;
import dev.adityaraj.steadyflow.engine.api.RetryPolicy;
import dev.adityaraj.steadyflow.engine.api.StepDefinition;
import dev.adityaraj.steadyflow.engine.api.StepHandler;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.engine.api.WorkflowRegistry;
import dev.adityaraj.steadyflow.engine.internal.TaskRepository;
import dev.adityaraj.steadyflow.engine.internal.WorkflowRepository;
import dev.adityaraj.steadyflow.engine.testing.EngineTestDatabase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** The worker's side of the engine meters (ADR 0026): claims, recoveries and the periodically refreshed gauges. */
class WorkerMetricsIT {

    private static final Duration LEASE = Duration.ofMillis(600);
    private static final RetryPolicy RETRY = new RetryPolicy(Duration.ofMillis(20), Duration.ofMillis(100), 3);
    private static final EngineSettings ENGINE = new EngineSettings(LEASE, RETRY, Duration.ofSeconds(10), Duration.ofSeconds(1));
    private static final WorkerSettings WORKER =
            new WorkerSettings(4, Duration.ofMillis(20), Duration.ofMillis(50), Duration.ofSeconds(5), Duration.ofSeconds(5));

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
    void takingOverACrashedWorkersTaskCountsAsALeaseExpiry() {
        WorkflowRegistry workflows = registry(c -> StepResult.completed(null));
        db.engine(workflows).start("t", "k", "p", "{}");
        assertThat(db.tasks.claim("crashed", 1, LEASE)).hasSize(1);

        Worker worker = new Worker("w1", db.tasks, db.processor(workflows, "w1", ENGINE, metrics), ENGINE, WORKER, metrics);
        worker.start();
        try {
            await("the step to be recorded", Duration.ofSeconds(10), () -> count(EngineMetrics.COMPLETED) == 1);
        } finally {
            worker.stop();
        }

        assertThat(count(EngineMetrics.CLAIMED)).isEqualTo(1);
        assertThat(count(EngineMetrics.LEASE_EXPIRED)).as("w1 recovered the crashed worker's task").isEqualTo(1);
        assertThat(registry.get(EngineMetrics.LATENESS).timer().count()).isEqualTo(1);
        assertThat(registry.get(EngineMetrics.LATENESS).timer().max(TimeUnit.SECONDS))
                .as("claimed soon after the lease ran out").isLessThan(5.0);
    }

    @Test
    void theGaugesShowTheOldestDueTaskAndTheDeadLetteredRuns() {
        WorkflowRegistry workflows = registry(c -> StepResult.fail("permanent"));
        db.engine(workflows).start("t", "dead", "p", "{}");
        db.processor(workflows, "w1", ENGINE, metrics).process(db.tasks.claim("w1", 1, LEASE).getFirst());
        db.engine(workflows).start("t", "waiting", "p", "{}");
        db.jdbc.sql("UPDATE engine.task SET run_at = now() - interval '5 seconds'").update();

        QueueGauges gauges = new QueueGauges(db.tasks, db.workflows, metrics, Duration.ofMillis(50));
        gauges.start();
        try {
            await("the first refresh", Duration.ofSeconds(5), () -> !Double.isNaN(dlqSize()));
        } finally {
            gauges.stop();
        }

        assertThat(dlqSize()).isEqualTo(1.0);
        assertThat(oldestDueSeconds()).isCloseTo(5.0, within(1.0));
    }

    @Test
    void aFailedRefreshShowsNaNRatherThanAStaleValue() {
        metrics.queue(Duration.ofSeconds(3), 2);
        // Nothing listens on port 1, so the connection is refused at once.
        JdbcClient unreachable = JdbcClient.create(new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:1/none"));
        QueueGauges gauges = new QueueGauges(new TaskRepository(unreachable), new WorkflowRepository(unreachable),
                metrics, Duration.ofSeconds(15));

        gauges.refresh();

        assertThat(dlqSize()).isNaN();
        assertThat(oldestDueSeconds()).isNaN();
    }

    private double count(String name) {
        return registry.get(name).counter().count();
    }

    private double dlqSize() {
        return registry.get(EngineMetrics.DLQ_SIZE).gauge().value();
    }

    private double oldestDueSeconds() {
        return registry.get(EngineMetrics.OLDEST_DUE_AGE).timeGauge().value(TimeUnit.SECONDS);
    }

    private static WorkflowRegistry registry(StepHandler handler) {
        return new WorkflowRegistry(List.of(new WorkflowDefinition("t", List.of(
                new StepDefinition("only", handler, RETRY, ENGINE.defaultExecutionTimeout())))));
    }

    private static void await(String what, Duration timeout, BooleanSupplier condition) {
        Instant deadline = Instant.now().plus(timeout);
        while (!condition.getAsBoolean()) {
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("timed out after " + timeout + " waiting for " + what);
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for " + what, e);
            }
        }
    }
}

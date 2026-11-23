package dev.adityaraj.steadyflow.chaos.scenarios;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import dev.adityaraj.steadyflow.chaos.harness.ChaosStack;
import dev.adityaraj.steadyflow.chaos.harness.InvariantChecker;
import dev.adityaraj.steadyflow.chaos.harness.Workload;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

/**
 * S-12: every worker is down for a minute. The API keeps accepting events, and nothing runs. Work waits in the
 * task table: new deliveries, retries whose backoff ends while nobody is there to run them, and the tasks the
 * workers held when they were killed, whose leases expire meanwhile. When the workers come back, all of it
 * runs, late but complete (design.md D4: a timer fires late, but it fires).
 *
 * <p>Retries wait up to 10 s here, the longest wait in this configuration, so a minute is six times longer
 * than anything waits. A longer outage would test nothing more and only make the suite slower.
 */
class AllWorkersDownChaosIT {

    private static final String SCENARIO = "S-12-all-workers-down";
    private static final Duration DOWN_FOR = Duration.ofMinutes(1);
    private static ChaosStack stack;

    @BeforeAll
    static void start() {
        Map<String, String> settings = ChaosStack.chaosDefaults();
        // Longer backoffs than the other scenarios, so retries are scheduled well into the outage.
        settings.put("STEADYFLOW_ENGINE_RETRY_BASE", "2s");
        settings.put("STEADYFLOW_ENGINE_RETRY_CAP", "10s");
        // Every endpoint fails at first. Without this, each circuit would open after 5 failures and hold the rest
        // back; that is S-5's subject, and here every delivery should be an ordinary retry.
        settings.put("STEADYFLOW_CIRCUIT_FAILURE_THRESHOLD", "1000000");
        stack = ChaosStack.start(SCENARIO, 2, Duration.ofSeconds(1), settings);
    }

    @AfterAll
    static void stop() {
        if (stack != null) {
            stack.close();
        }
    }

    @Test
    void workQueuedWhileEveryWorkerWasDownRunsWhenTheyReturn() throws Exception {
        Workload workload = Workload.create(stack, 2, 2, "FAIL");
        workload.post(10);
        int before = deliveries(workload);
        // Every delivery has failed once, so each has a retry scheduled.
        stack.awaitAtLeast("SELECT count(DISTINCT delivery_id) FROM webhook.delivery_attempt WHERE http_status = 500",
                before, Duration.ofSeconds(30));

        stack.workers().forEach(stack::kill);
        // A statement a worker had already sent may still commit just after the kill; let it land first.
        ChaosStack.sleep(Duration.ofMillis(500));
        Instant downAt = stack.dbNow();
        long scheduledAhead = stack.count("SELECT count(*) FROM engine.task WHERE run_at > '%s'".formatted(downAt));

        // The API doesn't need the workers: these are accepted and queued.
        int acceptedWhileDown = workload.post(10);
        workload.setMode("OK");
        ChaosStack.sleep(DOWN_FOR.minus(Duration.between(downAt, stack.dbNow())));

        Instant upFrom = stack.dbNow();
        Backlog backlog = backlog(downAt, upFrom);
        long ranWhileDown = stack.count("SELECT count(*) FROM engine.step_attempt WHERE started_at > '%s'".formatted(downAt));
        for (GenericContainer<?> worker : stack.workers()) {
            stack.restart(worker);
        }
        Instant upAt = stack.dbNow();

        InvariantChecker.Report report = new InvariantChecker(stack, workload.receiver()).check(SCENARIO,
                workload.accepted(), Duration.ofSeconds(120), List.of(
                        "both workers killed, down for " + Duration.between(downAt, upFrom).toMillis() / 1000.0
                                + " s by the database clock; restarting them took "
                                + Duration.between(upFrom, upAt).toMillis() / 1000.0 + " s",
                        scheduledAhead + " tasks were scheduled ahead (retries and the killed workers' leases) when they went down",
                        "at restart: " + backlog,
                        drained(upFrom),
                        acceptedWhileDown + " events accepted while the workers were down",
                        workload.accepted().size() + " events accepted, " + workload.rejected() + " not accepted"));
        assertThat(report.passed()).as(report.render()).isTrue();

        assertThat(ranWhileDown).as("attempts started while every worker was down").isZero();
        assertThat(acceptedWhileDown).as("events accepted while the workers were down").isEqualTo(20);
        assertThat(backlog.cameDueWhileDown()).as("retries and leases that came due while nobody could run them").isPositive();
        assertThat(backlog.queued()).as("tasks queued at restart: every delivery, none had run").isEqualTo(before + acceptedWhileDown * 2L);
        assertThat(backlog.queuedWhileDown()).as("tasks queued while the workers were down").isEqualTo(acceptedWhileDown * 2L);
        assertThat(stack.count("SELECT count(*) FROM webhook.delivery WHERE status <> 'DELIVERED'"))
                .as("deliveries not DELIVERED in the end").isZero();
    }

    /**
     * The task table just before the workers came back. {@code cameDueWhileDown}: tasks queued before the
     * workers went down, scheduled for later (a retry or a lease), whose time came while nobody could run them.
     */
    record Backlog(long queued, long queuedWhileDown, long cameDueWhileDown, double oldestOverdueSeconds) {
        @Override
        public String toString() {
            return ("%d tasks queued: %d from before the workers went down, %d of which came due while they were down,"
                    + " and %d new; the most overdue by %.1f s")
                    .formatted(queued, queued - queuedWhileDown, cameDueWhileDown, queuedWhileDown, oldestOverdueSeconds);
        }
    }

    private static Backlog backlog(Instant downAt, Instant now) throws Exception {
        try (Connection db = stack.connect(); PreparedStatement query = db.prepareStatement("""
                SELECT count(*), count(*) FILTER (WHERE created_at >= '%1$s'),
                       count(*) FILTER (WHERE created_at < '%1$s' AND run_at > '%1$s' AND run_at <= '%2$s'),
                       coalesce(extract(epoch FROM '%2$s'::timestamptz - min(run_at)), 0)
                FROM engine.task
                """.formatted(downAt, now)); ResultSet rs = query.executeQuery()) {
            rs.next();
            return new Backlog(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getDouble(4));
        }
    }

    /** How long after {@code from} the last attempt finished, by the database clock. */
    private static String drained(Instant from) throws Exception {
        try (Connection db = stack.connect(); PreparedStatement query = db.prepareStatement("""
                SELECT extract(epoch FROM max(finished_at) - '%1$s'::timestamptz) FROM engine.step_attempt
                WHERE finished_at > '%1$s'
                """.formatted(from)); ResultSet rs = query.executeQuery()) {
            rs.next();
            double seconds = rs.getDouble(1);
            return rs.wasNull() ? "no attempt finished after the workers began restarting"
                    : "the last attempt finished %.1f s after the workers began restarting".formatted(seconds);
        }
    }

    private static int deliveries(Workload workload) {
        return workload.accepted().values().stream().mapToInt(Integer::intValue).sum();
    }
}

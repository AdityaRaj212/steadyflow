package dev.adityaraj.steadyflow.chaos.scenarios;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import dev.adityaraj.steadyflow.chaos.harness.ChaosStack;
import dev.adityaraj.steadyflow.chaos.harness.InvariantChecker;
import dev.adityaraj.steadyflow.chaos.harness.Workload;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * S-1: a worker crashes while holding claims. Its leases run out (5 s here) and the other worker takes the work
 * over. Requests that were in flight when it died may have reached the receiver, so duplicates are expected,
 * and counted (S-8).
 */
class WorkerCrashChaosIT {

    private static final String SCENARIO = "S-1-worker-crash";
    /** Attempts worker-1 started and never finished: it died during them. */
    private static final String KILLED_MID_ATTEMPT = """
            SELECT count(*) FROM engine.step_attempt WHERE worker_id LIKE 'worker-1-%' AND outcome IS NULL
            """;
    private static ChaosStack stack;

    @BeforeAll
    static void start() {
        // The receiver answers after 1 s, so many deliveries are mid-request at any moment.
        stack = ChaosStack.start(SCENARIO, 2, Duration.ofSeconds(1), ChaosStack.chaosDefaults());
    }

    @AfterAll
    static void stop() {
        if (stack != null) {
            stack.close();
        }
    }

    @Test
    void aKilledWorkersClaimsAreTakenOverAfterTheLeaseAndEveryInvariantHolds() throws Exception {
        Workload workload = Workload.create(stack, 2, 3, "HANG");
        workload.post(100);

        awaitAtLeast(KILLED_MID_ATTEMPT, 5, Duration.ofSeconds(30));
        stack.kill(stack.worker(1));
        long killedMidAttempt = count(KILLED_MID_ATTEMPT);

        InvariantChecker.Report report = new InvariantChecker(stack, workload.receiver()).check(SCENARIO,
                workload.accepted(), Duration.ofSeconds(120),
                List.of("worker-1 was killed with " + killedMidAttempt + " attempts in progress",
                        workload.accepted().size() + " events accepted, " + workload.rejected() + " not accepted"));
        assertThat(report.passed()).as(report.render()).isTrue();

        // Every delivery the dead worker was in the middle of was finished by the surviving worker.
        long takenOver = count("""
                SELECT count(DISTINCT a.workflow_id) FROM engine.step_attempt a
                WHERE  a.worker_id LIKE 'worker-1-%' AND a.outcome IS NULL
                  AND  EXISTS (SELECT 1 FROM engine.step_attempt b
                               WHERE b.workflow_id = a.workflow_id AND b.step_index = a.step_index
                                 AND b.attempt > a.attempt AND b.worker_id LIKE 'worker-2-%' AND b.outcome IS NOT NULL)
                """);
        long interrupted = count("""
                SELECT count(DISTINCT workflow_id) FROM engine.step_attempt WHERE worker_id LIKE 'worker-1-%' AND outcome IS NULL
                """);
        assertThat(interrupted).as("worker-1 died holding work").isPositive();
        assertThat(takenOver).as("worker-2 finished every delivery worker-1 was in the middle of").isEqualTo(interrupted);
    }

    private static long count(String sql) throws SQLException {
        try (Connection db = stack.connect()) {
            return InvariantChecker.count(db, sql);
        }
    }

    private static void awaitAtLeast(String sql, long minimum, Duration timeout) throws Exception {
        Instant deadline = Instant.now().plus(timeout);
        while (count(sql) < minimum) {
            assertThat(Instant.now()).as("waiting for: " + sql.strip()).isBefore(deadline);
            Thread.sleep(100);
        }
    }
}

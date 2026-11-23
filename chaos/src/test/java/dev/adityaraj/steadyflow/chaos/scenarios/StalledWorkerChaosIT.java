package dev.adityaraj.steadyflow.chaos.scenarios;

import static org.assertj.core.api.Assertions.assertThat;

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
 * S-2: a worker stalls while holding claims. {@code docker pause} freezes it, so it can't heartbeat, but its
 * process, connections and in-flight HTTP requests survive. Its leases run out and the other worker claims the
 * tasks, which moves their tokens. When it is unpaused, none of its results for those tasks may be recorded.
 *
 * <p>Two writes check the token (design.md D2). On waking, the worker's overdue heartbeat usually runs first:
 * its {@code UPDATE ... AND lease_token = :token} matches nothing, so the worker marks the leases lost and
 * stops those steps. If a step's result is already in hand, the recording transaction's fenced {@code DELETE}
 * rejects it instead. A pause can't be aimed between a step finishing and its result being recorded, so that
 * second path is tested deterministically in WorkflowEngineIT; this scenario reports which path each lost
 * task took.
 *
 * <p>The timing is the worst case for state. The lease is 5 s, so the takeover claims come 3.3 to 5 s after
 * the pause; the receiver takes 10 s to answer, so they are still waiting at 13 s. The frozen worker wakes at
 * 8 s and gets its own answers at about 10 s. In between, both workers hold the same tasks, and the task rows
 * still exist for a late write to overwrite. A late write that got in would show in INV-2's ordering check.
 * The margins are seconds wide because a container can take a moment to resume after {@code docker unpause}.
 */
class StalledWorkerChaosIT {

    private static final String SCENARIO = "S-2-stalled-worker";
    private static final Duration RECEIVER_HANG = Duration.ofSeconds(10);
    /** Longer than the lease (5 s in chaosDefaults), well short of the lease plus the receiver's delay. */
    private static final Duration FROZEN_FOR = Duration.ofSeconds(8);
    /** Worker-1's unfinished attempts whose request is out: the delivery log row is written just before sending. */
    private static final String WORKER_1_SENT = """
            SELECT count(*) FROM engine.step_attempt a
            JOIN   webhook.delivery d ON d.workflow_id = a.workflow_id
            JOIN   webhook.delivery_attempt da ON da.delivery_id = d.id AND da.attempt_no = a.attempt
            WHERE  a.worker_id LIKE 'worker-1-%' AND a.outcome IS NULL AND da.duration_ms IS NULL
            """;
    private static final String COMPLETED_BY = """
            SELECT count(*) FROM engine.step_attempt WHERE worker_id LIKE 'worker-%d-%%' AND outcome = 'COMPLETED'
            """;
    private static ChaosStack stack;

    @BeforeAll
    static void start() {
        Map<String, String> settings = ChaosStack.chaosDefaults();
        // Long enough that the frozen worker's requests end with the receiver's answer, not a timeout, on waking.
        settings.put("STEADYFLOW_HTTP_REQUEST_TIMEOUT", "30s");
        stack = ChaosStack.start(SCENARIO, 2, RECEIVER_HANG, settings);
    }

    @AfterAll
    static void stop() {
        if (stack != null) {
            stack.close();
        }
    }

    @Test
    void aFrozenWorkersLateResultsAreRejectedAndItKeepsWorkingAfterwards() throws Exception {
        GenericContainer<?> worker1 = stack.worker(1);
        Workload workload = Workload.create(stack, 2, 2, "OK");
        // Warm up: a worker's first delivery is slow (class loading, the first connection). Frozen then, it would
        // send its requests only after waking, which is a different case.
        postUntil(workload, "SELECT least((" + COMPLETED_BY.formatted(1) + "), (" + COMPLETED_BY.formatted(2) + "))", 1,
                "both workers delivered during the warm-up");
        int warmUp = workload.accepted().values().stream().mapToInt(Integer::intValue).sum();
        stack.awaitAtLeast("SELECT count(*) FROM webhook.delivery WHERE status = 'DELIVERED'", warmUp, Duration.ofSeconds(30));

        workload.setMode("HANG");
        postUntil(workload, WORKER_1_SENT, 3, "worker-1 sent some requests");
        ChaosStack.sleep(Duration.ofMillis(200));  // the last rows were written just before their requests went out

        stack.pause(worker1);
        Instant pausedAt = stack.dbNow();
        ChaosStack.sleep(FROZEN_FOR);
        stack.unpause(worker1);
        Instant unpausedAt = stack.dbNow();

        // Attempts worker-1 had started and not finished when it froze. Their rows were written before the pause;
        // any result for them was written after it, since worker-1 could write nothing while frozen.
        String frozen = """
                a.worker_id LIKE 'worker-1-%%' AND a.started_at < '%s'
                AND (a.finished_at IS NULL OR a.finished_at > '%s')
                """.formatted(pausedAt, pausedAt);
        String takenOver = frozen + """
                AND EXISTS (SELECT 1 FROM engine.step_attempt b
                            WHERE b.workflow_id = a.workflow_id AND b.step_index = a.step_index AND b.attempt > a.attempt
                              AND b.worker_id LIKE 'worker-2-%%' AND b.started_at < '%s'
                """.formatted(unpausedAt);
        long frozenAttempts = attempts(frozen);
        long takenOverWhileFrozen = attempts(takenOver + ")");
        assertThat(takenOverWhileFrozen).as("worker-2 claimed some of the frozen worker's tasks while it was frozen").isPositive();

        // Worker-1 wakes and finishes its old requests; its answers come about 10 s after the pause. For each task
        // worker-2 owns now, it should log one of two lines: the fence rejected the result, or a heartbeat found
        // the lease lost first. Give it time, but check only after the invariants: if a late write got in, there
        // is no such line, and the report says what went wrong.
        Instant deadline = Instant.now().plus(RECEIVER_HANG).plusSeconds(10);
        while (lostLeaseLines(worker1) < takenOverWhileFrozen && Instant.now().isBefore(deadline)) {
            ChaosStack.sleep(Duration.ofMillis(200));
        }

        // Worker-1 isn't a zombie for good: it takes and completes new work as usual.
        workload.setMode("OK");
        postUntil(workload, """
                SELECT count(*) FROM engine.step_attempt
                WHERE worker_id LIKE 'worker-1-%%' AND outcome = 'COMPLETED' AND started_at > '%s'
                """.formatted(unpausedAt), 1, "worker-1 completed new deliveries after waking");

        InvariantChecker.Report report = new InvariantChecker(stack, workload.receiver()).check(SCENARIO,
                workload.accepted(), Duration.ofSeconds(120), List.of(
                        "worker-1 was frozen for " + Duration.between(pausedAt, unpausedAt).toMillis() / 1000.0
                                + " s by the database clock, with " + frozenAttempts + " attempts in progress",
                        takenOverWhileFrozen + " of them were claimed by worker-2 while worker-1 was frozen",
                        "worker-1's log after waking: " + count(worker1, "lease lost, result discarded")
                                + " results rejected by the fence, " + count(worker1, "lease lost while the step ran")
                                + " steps stopped because a heartbeat found the lease lost first",
                        workload.accepted().size() + " events accepted, " + workload.rejected() + " not accepted"));
        assertThat(report.passed()).as(report.render()).isTrue();
        assertThat(lostLeaseLines(worker1)).as("worker-1 reported each task it lost").isGreaterThanOrEqualTo(takenOverWhileFrozen);

        // The worst case happened: when worker-1 woke, worker-2's claim of the same task was still in flight.
        long heldByBoth = attempts(takenOver + " AND (b.finished_at IS NULL OR b.finished_at > '%s'))".formatted(unpausedAt));
        assertThat(heldByBoth).as("tasks worker-1 woke up holding while worker-2's claim was still in flight").isPositive();
        // None of worker-1's results for the tasks it lost were recorded.
        assertThat(attempts(takenOver + ") AND a.outcome IS NOT NULL")).as("late results recorded").isZero();
    }

    /**
     * Whichever worker polls first takes a whole batch, so this posts one event per tenant at a time until
     * {@code sql} returns at least {@code minimum}.
     */
    private static void postUntil(Workload workload, String sql, long minimum, String what) throws Exception {
        for (int round = 1; stack.count(sql) < minimum; round++) {
            assertThat(round).as(what).isLessThanOrEqualTo(30);
            workload.post(1);
            ChaosStack.sleep(Duration.ofMillis(300));
        }
    }

    private static long attempts(String where) throws Exception {
        return stack.count("SELECT count(*) FROM engine.step_attempt a WHERE " + where);
    }

    private static long lostLeaseLines(GenericContainer<?> worker) {
        return count(worker, "lease lost, result discarded") + count(worker, "lease lost while the step ran");
    }

    private static long count(GenericContainer<?> container, String text) {
        return container.getLogs().lines().filter(line -> line.contains(text)).count();
    }
}

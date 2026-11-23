package dev.adityaraj.steadyflow.chaos.scenarios;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import dev.adityaraj.steadyflow.chaos.harness.ChaosStack;
import dev.adityaraj.steadyflow.chaos.harness.InvariantChecker;
import dev.adityaraj.steadyflow.chaos.harness.Workload;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

/**
 * S-5: one endpoint hangs on every request while four healthy endpoints keep receiving events (design.md D10).
 * Two mechanisms keep the hanging endpoint from taking the workers with it:
 * <ul>
 *   <li>the bulkhead caps the requests one worker has open to one endpoint, so the rest of its slots stay
 *       free for other endpoints;</li>
 *   <li>after a run of failures the circuit opens, and deliveries to the endpoint are deferred without being
 *       sent, until a single probe finds it answering again.</li>
 * </ul>
 * Each worker has 8 slots here and the bulkhead allows 2 per endpoint, so without the bulkhead a burst for the
 * hanging endpoint would fill every slot for a whole request timeout.
 *
 * <p>The bulkhead is checked from the delivery log: every request has a start time from the database and a
 * duration, so the overlap between one worker's requests to the endpoint can be counted. The duration is timed
 * from after the start row is written, so a computed interval never ends later than the request really did,
 * and the count can't exceed the true number.
 */
class PersistentFailureChaosIT {

    private static final String SCENARIO = "S-5-persistent-failure";
    private static final Duration RECEIVER_HANG = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(2);
    private static final int MAX_IN_FLIGHT = 8;
    private static final int BULKHEAD = 2;
    private static final int WORKERS = 2;
    private static final Duration ROUND = Duration.ofMillis(250);
    private static ChaosStack stack;

    @BeforeAll
    static void start() {
        Map<String, String> settings = ChaosStack.chaosDefaults();
        settings.put("STEADYFLOW_HTTP_REQUEST_TIMEOUT", REQUEST_TIMEOUT.toMillis() + "ms");
        settings.put("STEADYFLOW_WORKER_MAX_IN_FLIGHT", Integer.toString(MAX_IN_FLIGHT));
        settings.put("STEADYFLOW_BULKHEAD_PER_ENDPOINT", Integer.toString(BULKHEAD));
        settings.put("STEADYFLOW_BULKHEAD_DEFER", "200ms");
        // Short open periods, so the hanging endpoint is probed a few times during the run.
        settings.put("STEADYFLOW_CIRCUIT_OPEN_BASE", "2s");
        settings.put("STEADYFLOW_CIRCUIT_OPEN_CAP", "4s");
        settings.put("STEADYFLOW_CIRCUIT_PROBE_LEASE", "10s");
        settings.put("STEADYFLOW_CIRCUIT_DEFER_JITTER", "500ms");
        stack = ChaosStack.start(SCENARIO, WORKERS, RECEIVER_HANG, settings);
    }

    @AfterAll
    static void stop() {
        if (stack != null) {
            stack.close();
        }
    }

    @Test
    void aHangingEndpointHoldsOnlyItsBulkheadSlotsAndItsCircuitOpensWhileOthersKeepDelivering() throws Exception {
        Workload healthy = Workload.create(stack, 2, 2, "OK");
        Workload failing = Workload.create(stack, 1, 1, "HANG");
        String healthyUrls = urls(healthy);
        String failingUrls = urls(failing);

        // Warm-up: the first deliveries are slow (class loading, first connections) and would blur the baseline.
        healthy.post(5);
        awaitAllDelivered(healthy);

        // Baseline: healthy traffic alone.
        Instant baselineFrom = stack.dbNow();
        for (int round = 0; round < 20; round++) {
            healthy.post(1);
            ChaosStack.sleep(ROUND);
        }
        awaitAllDelivered(healthy);

        // Fault: the same healthy traffic, plus two events a round for the hanging endpoint.
        Instant faultFrom = stack.dbNow();
        for (int round = 0; round < 80; round++) {
            failing.post(2);
            healthy.post(1);
            ChaosStack.sleep(ROUND);
        }
        Instant faultTo = stack.dbNow();
        long openAtEnd = stack.count("""
                SELECT count(*) FROM webhook.endpoint_circuit c JOIN webhook.endpoint e ON e.id = c.endpoint_id
                WHERE e.url IN (%s) AND c.state <> 'CLOSED'
                """.formatted(failingUrls));
        long sentWhileFailing = stack.count("""
                SELECT count(*) FROM webhook.delivery_attempt da JOIN webhook.delivery d ON d.id = da.delivery_id
                JOIN webhook.endpoint e ON e.id = d.endpoint_id
                WHERE e.url IN (%s) AND da.started_at < '%s'
                """.formatted(failingUrls, faultTo));
        int failingDeliveries = failing.accepted().size();

        // The endpoint recovers; its probe succeeds, the circuit closes and the deferred deliveries go out.
        failing.setMode("OK");
        Map<String, Integer> accepted = new HashMap<>(healthy.accepted());
        accepted.putAll(failing.accepted());
        stack.awaitAtLeast("SELECT count(*) FROM webhook.delivery WHERE status IN ('DELIVERED', 'DEAD_LETTERED')",
                accepted.values().stream().mapToInt(Integer::intValue).sum(), Duration.ofSeconds(120));
        // Requests that timed out on our side may still be waiting at the receiver; let them be recorded.
        ChaosStack.sleep(RECEIVER_HANG.plusSeconds(1));

        Waits baseline = waits(healthyUrls, baselineFrom, faultFrom);
        Waits duringFault = waits(healthyUrls, faultFrom, faultTo);
        long perWorkerPeak = peakOpenRequestsPerWorker(failingUrls);
        long opened = workers(w -> ChaosStack.logLines(w, "-> OPEN"));
        long circuitDeferrals = workers(w -> ChaosStack.logLines(w, "delivery deferred: circuit"));
        long bulkheadDeferrals = workers(w -> ChaosStack.logLines(w, "delivery deferred: bulkhead full"));
        long healthyRetried = stack.count("""
                SELECT count(*) FROM webhook.delivery_attempt da JOIN webhook.delivery d ON d.id = da.delivery_id
                JOIN webhook.endpoint e ON e.id = d.endpoint_id
                WHERE e.url IN (%s) AND (da.attempt_no > 1 OR da.http_status IS DISTINCT FROM 200)
                """.formatted(healthyUrls));

        InvariantChecker.Report report = new InvariantChecker(stack, healthy.receiver()).check(SCENARIO, accepted,
                Duration.ofSeconds(60), List.of(
                        "healthy endpoints, time from accepted to first send: baseline " + baseline
                                + "; while one endpoint hung " + duringFault,
                        failingDeliveries + " deliveries to the hanging endpoint while it hung, " + sentWhileFailing
                                + " requests sent to it",
                        "most requests one worker had open to the hanging endpoint at once: " + perWorkerPeak
                                + " (bulkhead " + BULKHEAD + ", worker slots " + MAX_IN_FLIGHT + ")",
                        "workers' logs: circuit opened " + opened + " times, " + circuitDeferrals
                                + " deferrals by the circuit, " + bulkheadDeferrals + " by the bulkhead",
                        accepted.size() + " events accepted, " + (healthy.rejected() + failing.rejected()) + " not accepted"));
        assertThat(report.passed()).as(report.render()).isTrue();

        assertThat(perWorkerPeak).as("requests one worker had open to the hanging endpoint at once")
                .isPositive().isLessThanOrEqualTo(BULKHEAD);
        assertThat(opened).as("the hanging endpoint's circuit opened").isPositive();
        assertThat(openAtEnd).as("its circuit was still open or probing when the fault phase ended").isEqualTo(1);
        assertThat(circuitDeferrals).as("deliveries deferred by the open circuit").isPositive();
        assertThat(healthyRetried).as("healthy deliveries that needed more than one attempt").isZero();
        // A healthy delivery stuck behind requests to the hanging endpoint waits for one of them to time out.
        // With the bulkhead and the circuit both disabled, the healthy deliveries' p95 wait rose to about 11 s.
        assertThat(duringFault.max()).as("longest healthy wait while one endpoint hung, in ms")
                .isLessThan(REQUEST_TIMEOUT.toMillis());
        assertThat(stack.count("SELECT count(*) FROM webhook.delivery WHERE status <> 'DELIVERED'"))
                .as("deliveries not DELIVERED in the end").isZero();
    }

    /** Waits from acceptance to the first send, in milliseconds, for deliveries accepted in [from, to). */
    record Waits(long count, double p50, double p95, double max) {
        @Override
        public String toString() {
            return "p50 %.0f ms, p95 %.0f ms, max %.0f ms over %d deliveries".formatted(p50, p95, max, count);
        }
    }

    private static Waits waits(String urls, Instant from, Instant to) throws Exception {
        try (Connection db = stack.connect(); PreparedStatement query = db.prepareStatement("""
                SELECT count(*), percentile_cont(0.5) WITHIN GROUP (ORDER BY ms),
                       percentile_cont(0.95) WITHIN GROUP (ORDER BY ms), max(ms)
                FROM (SELECT extract(epoch FROM min(da.started_at) - d.created_at) * 1000 AS ms
                      FROM   webhook.delivery d
                      JOIN   webhook.endpoint e ON e.id = d.endpoint_id
                      JOIN   webhook.delivery_attempt da ON da.delivery_id = d.id
                      WHERE  e.url IN (%s) AND d.created_at >= '%s' AND d.created_at < '%s'
                      GROUP  BY d.id, d.created_at) w
                """.formatted(urls, from, to)); ResultSet rs = query.executeQuery()) {
            rs.next();
            return new Waits(rs.getLong(1), rs.getDouble(2), rs.getDouble(3), rs.getDouble(4));
        }
    }

    /**
     * The most requests to these endpoints that one worker had open at the same moment. For each request, count
     * the same worker's requests that had started by then and not yet ended, itself included. The worker comes
     * from the engine attempt the request was made in.
     */
    private static long peakOpenRequestsPerWorker(String urls) throws Exception {
        return stack.count("""
                WITH sent AS (
                    SELECT sa.worker_id, da.id, da.started_at AS s,
                           da.started_at + da.duration_ms * interval '1 millisecond' AS e
                    FROM   webhook.delivery_attempt da
                    JOIN   webhook.delivery d ON d.id = da.delivery_id
                    JOIN   webhook.endpoint ep ON ep.id = d.endpoint_id
                    JOIN   engine.step_attempt sa ON sa.workflow_id = d.workflow_id AND sa.attempt = da.attempt_no
                    WHERE  ep.url IN (%s) AND da.duration_ms IS NOT NULL)
                SELECT coalesce(max(n), 0) FROM (
                    SELECT a.id, count(*) AS n FROM sent a
                    JOIN   sent b ON b.worker_id = a.worker_id AND b.s <= a.s AND a.s < b.e
                    GROUP  BY a.id) per_request
                """.formatted(urls));
    }

    private static void awaitAllDelivered(Workload workload) throws Exception {
        stack.awaitAtLeast("""
                SELECT count(*) FROM webhook.delivery d JOIN webhook.endpoint e ON e.id = d.endpoint_id
                WHERE e.url IN (%s) AND d.status = 'DELIVERED'
                """.formatted(urls(workload)), workload.accepted().values().stream().mapToInt(Integer::intValue).sum(),
                Duration.ofSeconds(60));
    }

    private static String urls(Workload workload) {
        return workload.endpoints().stream().map(name -> "'http://receiver:9000/hooks/" + name + "'")
                .collect(Collectors.joining(", "));
    }

    private static long workers(java.util.function.ToLongFunction<GenericContainer<?>> perWorker) {
        return stack.workers().stream().mapToLong(perWorker).sum();
    }
}

package dev.adityaraj.steadyflow.chaos.scenarios;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import dev.adityaraj.steadyflow.chaos.harness.ChaosStack;
import dev.adityaraj.steadyflow.chaos.harness.InvariantChecker;
import dev.adityaraj.steadyflow.chaos.harness.Receiver;
import dev.adityaraj.steadyflow.chaos.harness.Workload;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * S-8: a delivery succeeds but the acknowledgement is lost. The receiver takes 2 s to answer and the HTTP
 * timeout is 1 s, so every request it gets while hanging is applied after the sender has given up and
 * recorded a timeout. Once the receiver answers promptly, the retry succeeds, and the receiver sees it as a
 * duplicate with the same {@code webhook-id}: the at-least-once trade-off, made harmless by the stable id.
 *
 * <p>No process dies here. S-1 covers the other way to lose an acknowledgement, a worker killed mid-request.
 */
class LostAcknowledgementChaosIT {

    private static final String SCENARIO = "S-8-lost-acknowledgement";
    private static final Duration RECEIVER_HANG = Duration.ofSeconds(2);
    private static final String TIMED_OUT = """
            SELECT count(*) FROM webhook.delivery_attempt WHERE error LIKE 'HttpTimeoutException%'
            """;
    private static ChaosStack stack;

    @BeforeAll
    static void start() {
        Map<String, String> settings = ChaosStack.chaosDefaults();
        settings.put("STEADYFLOW_HTTP_REQUEST_TIMEOUT", "1s");
        // Timeouts count as circuit failures; keep the open periods short so the scenario stays short.
        settings.put("STEADYFLOW_CIRCUIT_OPEN_BASE", "1s");
        settings.put("STEADYFLOW_CIRCUIT_OPEN_CAP", "2s");
        settings.put("STEADYFLOW_CIRCUIT_DEFER_JITTER", "200ms");
        stack = ChaosStack.start(SCENARIO, 2, RECEIVER_HANG, settings);
    }

    @AfterAll
    static void stop() {
        if (stack != null) {
            stack.close();
        }
    }

    @Test
    void anAppliedDeliveryWhoseAnswerWasLostIsRepeatedWithTheSameIdAndCounted() throws Exception {
        Workload workload = Workload.create(stack, 2, 2, "HANG");
        workload.post(10);
        int deliveries = workload.accepted().values().stream().mapToInt(Integer::intValue).sum();

        stack.awaitAtLeast(TIMED_OUT, deliveries / 2, Duration.ofSeconds(30));
        workload.setMode("OK");
        stack.awaitAtLeast("SELECT count(*) FROM webhook.delivery WHERE status IN ('DELIVERED', 'DEAD_LETTERED')",
                deliveries, Duration.ofSeconds(120));
        // Requests that timed out on our side may still be waiting at the receiver; let them finish and be recorded.
        ChaosStack.sleep(RECEIVER_HANG.plusSeconds(1));

        long timedOut = stack.count(TIMED_OUT);
        InvariantChecker.Report report = new InvariantChecker(stack, workload.receiver()).check(SCENARIO,
                workload.accepted(), Duration.ofSeconds(60), List.of(
                        timedOut + " attempts recorded as timed out while the receiver was slow",
                        workload.accepted().size() + " events accepted, " + workload.rejected() + " not accepted"));
        assertThat(report.passed()).as(report.render()).isTrue();

        // Each timed-out attempt was in fact applied: the receiver saw exactly one duplicate per timeout, for the
        // same delivery. So the acknowledgement was lost, not the delivery, and nothing else caused a repeat.
        Map<String, Long> timeoutsPerDelivery = timeoutsPerDelivery();
        Map<String, Long> duplicatesPerDelivery = new HashMap<>();
        for (Receiver.Request request : workload.receiver().requests()) {
            if (request.duplicate()) {
                duplicatesPerDelivery.merge(request.endpoint() + "/" + request.webhookId(), 1L, Long::sum);
            }
        }
        Set<String> keys = new HashSet<>(timeoutsPerDelivery.keySet());
        keys.addAll(duplicatesPerDelivery.keySet());
        long mismatched = keys.stream()
                .filter(k -> !timeoutsPerDelivery.getOrDefault(k, 0L).equals(duplicatesPerDelivery.getOrDefault(k, 0L)))
                .count();
        assertThat(timedOut).as("acknowledgements lost").isPositive();
        assertThat(report.duplicates()).as("duplicates at the receiver").isEqualTo(timedOut);
        assertThat(mismatched).as("deliveries whose duplicates don't match their timed-out attempts").isZero();
        assertThat(stack.count("SELECT count(*) FROM webhook.delivery WHERE status = 'DELIVERED'"))
                .as("every delivery got through in the end").isEqualTo(deliveries);
    }

    /** Timed-out attempts per delivery, keyed like the receiver's records: endpoint name / webhook-id. */
    private static Map<String, Long> timeoutsPerDelivery() throws Exception {
        Map<String, Long> timeouts = new HashMap<>();
        try (Connection db = stack.connect(); PreparedStatement query = db.prepareStatement("""
                SELECT substring(e.url from '/hooks/([^/?#]+)') || '/' || d.event_id::text, count(*)
                FROM   webhook.delivery_attempt a
                JOIN   webhook.delivery d ON d.id = a.delivery_id
                JOIN   webhook.endpoint e ON e.id = d.endpoint_id
                WHERE  a.error LIKE 'HttpTimeoutException%'
                GROUP BY 1
                """); ResultSet rs = query.executeQuery()) {
            while (rs.next()) {
                timeouts.put(rs.getString(1), rs.getLong(2));
            }
        }
        return timeouts;
    }
}

package dev.adityaraj.steadyflow.webhook.circuit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import dev.adityaraj.steadyflow.chaos.receiver.TestReceiver;
import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR 0012 against real PostgreSQL and a real worker: the circuit opens on a failing endpoint and holds its
 * deliveries back without spending attempts, healthy endpoints carry on (S-5), one worker wins each probe, and the
 * bulkhead caps in-flight requests per endpoint. Runs its own application with short circuit timings.
 */
class CircuitBreakerIT {

    private static final Duration WAIT = Duration.ofSeconds(20);
    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        app = WebhookTestApp.isolated(Duration.ofSeconds(3),
                "--steadyflow.circuit.failure-threshold=2",
                "--steadyflow.circuit.open-base=3s",
                "--steadyflow.circuit.open-cap=12s",
                "--steadyflow.circuit.probe-lease=5s",
                "--steadyflow.circuit.defer-jitter=200ms",
                "--steadyflow.bulkhead.per-endpoint=1",
                "--steadyflow.bulkhead.defer=200ms",
                "--steadyflow.engine.retry.base=100ms",
                "--steadyflow.engine.retry.max-attempts=10",
                "--steadyflow.http.request-timeout=10s");
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    @Test
    void aFailingEndpointsCircuitOpensWithoutSlowingAHealthyOneAndClosesWhenItRecovers() throws Exception {
        String key = app.newTenant("circuit-s5");
        String bad = "bad-" + UUID.randomUUID();
        String good = "good-" + UUID.randomUUID();
        UUID badEndpoint = app.newReceiverEndpoint(key, bad, List.of("to.bad"));
        app.newReceiverEndpoint(key, good, List.of("to.good"));
        app.receiver.setMode(bad, TestReceiver.Mode.FAIL);

        String first = eventId(app.postEvent(key, "s5-1", "to.bad", "{}"));
        WebhookTestApp.await("the circuit to open after 2 failures", WAIT, () -> "OPEN".equals(state(badEndpoint)));
        int callsWhenOpened = app.receiver.received(bad).size();
        assertThat(callsWhenOpened).isEqualTo(2);

        // While it is open: another delivery to the bad endpoint is held back, a healthy endpoint is unaffected.
        String second = eventId(app.postEvent(key, "s5-2", "to.bad", "{}"));
        String healthy = eventId(app.postEvent(key, "s5-3", "to.good", "{}"));
        awaitStatus(key, healthy, "DELIVERED");
        Thread.sleep(500);
        assertThat(app.receiver.received(bad)).as("no calls to the bad endpoint while its circuit is open")
                .hasSize(callsWhenOpened);
        assertThat(attempts(key, delivery(key, second))).as("a deferral leaves no attempt").isEmpty();

        app.receiver.setMode(bad, TestReceiver.Mode.OK);
        awaitStatus(key, first, "DELIVERED");
        awaitStatus(key, second, "DELIVERED");
        assertThat(state(badEndpoint)).isEqualTo("CLOSED");
        assertThat(attempts(key, delivery(key, first)).valueStream().map(a -> a.get("http_status").asInt()).toList())
                .as("two failures, then the probe or a delivery after it succeeded").containsExactly(500, 500, 200);
        JsonNode secondAttempts = attempts(key, delivery(key, second));
        assertThat(secondAttempts.valueStream().map(a -> a.get("attempt_no").asInt()).toList())
                .as("its deferrals were not counted, so it was delivered on attempt 1").containsExactly(1);
    }

    @Test
    void onlyOneOfManyConcurrentWorkersClaimsTheProbe() throws Exception {
        UUID endpoint = endpointWithOpenCircuitDueForAProbe("probe-race");
        CircuitRepository circuits = app.context.getBean(CircuitRepository.class);
        int racers = 16;
        CountDownLatch go = new CountDownLatch(1);
        List<Future<OptionalLong>> claims = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(racers)) {
            for (int i = 0; i < racers; i++) {
                claims.add(pool.submit(() -> {
                    go.await();
                    return circuits.claimProbe(endpoint, Duration.ofSeconds(30));
                }));
            }
            go.countDown();
            int winners = 0;
            for (Future<OptionalLong> claim : claims) {
                winners += claim.get().isPresent() ? 1 : 0;
            }
            assertThat(winners).isEqualTo(1);
        }
        assertThat(state(endpoint)).isEqualTo("HALF_OPEN");
    }

    @Test
    void aProbeWhoseClaimLapsedCanBeClaimedAgainWithANewToken() throws Exception {
        UUID endpoint = endpointWithOpenCircuitDueForAProbe("probe-lapse");
        CircuitRepository circuits = app.context.getBean(CircuitRepository.class);

        OptionalLong first = circuits.claimProbe(endpoint, Duration.ofMillis(200));
        assertThat(first).isPresent();
        assertThat(circuits.claimProbe(endpoint, Duration.ofMillis(200))).as("still claimed").isEmpty();
        Thread.sleep(300);
        OptionalLong second = circuits.claimProbe(endpoint, Duration.ofSeconds(30));

        assertThat(second).isPresent();
        assertThat(second.getAsLong()).as("the first probe's outcome will no longer match").isGreaterThan(first.getAsLong());
    }

    @Test
    void theBulkheadHoldsBackASecondDeliveryToAHangingEndpointButNotOtherEndpoints() {
        String key = app.newTenant("bulkhead");
        String slow = "slow-" + UUID.randomUUID();
        String good = "fine-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, slow, List.of("to.slow"));
        app.newReceiverEndpoint(key, good, List.of("to.fine"));
        app.receiver.setMode(slow, TestReceiver.Mode.HANG);  // answers 200 after 3 s

        String first = eventId(app.postEvent(key, "bh-1", "to.slow", "{}"));
        WebhookTestApp.await("the first request to be in flight", WAIT, () -> attempts(key, delivery(key, first)).size() == 1);
        String second = eventId(app.postEvent(key, "bh-2", "to.slow", "{}"));
        String other = eventId(app.postEvent(key, "bh-3", "to.fine", "{}"));

        awaitStatus(key, other, "DELIVERED");
        assertThat(attempts(key, delivery(key, second))).as("held back while the slot is taken: no attempt yet").isEmpty();
        awaitStatus(key, first, "DELIVERED");
        awaitStatus(key, second, "DELIVERED");
        assertThat(attempts(key, delivery(key, second)).valueStream().map(a -> a.get("attempt_no").asInt()).toList())
                .containsExactly(1);
    }

    private static UUID endpointWithOpenCircuitDueForAProbe(String tenant) {
        String key = app.newTenant(tenant);
        UUID endpoint = app.newReceiverEndpoint(key, tenant + "-" + UUID.randomUUID(), List.of("unused.type"));
        app.jdbc.sql("""
                INSERT INTO webhook.endpoint_circuit (endpoint_id, state, openings, open_until)
                VALUES (:id, 'OPEN', 1, now() - interval '1 second')
                """).param("id", endpoint).update();
        return endpoint;
    }

    private static String state(UUID endpoint) {
        return app.jdbc.sql("SELECT state FROM webhook.endpoint_circuit WHERE endpoint_id = :id")
                .param("id", endpoint).query(String.class).optional().orElse("none");
    }

    private static String eventId(WebhookTestApp.Reply reply) {
        assertThat(reply.status()).as(reply.body()).isEqualTo(202);
        return reply.json().get("event_id").asString();
    }

    private static String delivery(String key, String eventId) {
        JsonNode deliveries = app.get("/v1/events/" + eventId + "/deliveries", key).json();
        assertThat(deliveries).hasSize(1);
        return deliveries.get(0).get("id").asString();
    }

    private static JsonNode attempts(String key, String deliveryId) {
        return app.get("/v1/deliveries/" + deliveryId + "/attempts", key).json();
    }

    private static void awaitStatus(String key, String eventId, String status) {
        WebhookTestApp.await("event " + eventId + " to be " + status, WAIT,
                () -> status.equals(app.get("/v1/events/" + eventId + "/deliveries", key).json().get(0).get("status").asString()));
    }
}

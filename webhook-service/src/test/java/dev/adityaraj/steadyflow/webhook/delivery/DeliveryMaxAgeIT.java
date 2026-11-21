package dev.adityaraj.steadyflow.webhook.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.adityaraj.steadyflow.chaos.receiver.TestReceiver;
import dev.adityaraj.steadyflow.engine.WorkflowEngine;
import dev.adityaraj.steadyflow.engine.api.WorkflowView;
import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR 0024 against real PostgreSQL and a real worker. A delivery held back by an open circuit or a full
 * bulkhead is dead-lettered once it is {@code max-age} old instead of being deferred forever. Requeue
 * restarts the clock. A delivery that can be sent is sent, however old it is.
 *
 * <p>The failure threshold is high so that the circuit opens only when a test opens it, by writing the row.
 */
class DeliveryMaxAgeIT {

    private static final Duration MAX_AGE = Duration.ofSeconds(3);
    private static final Duration WAIT = Duration.ofSeconds(20);
    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        app = WebhookTestApp.isolated(Duration.ofSeconds(8),
                "--steadyflow.delivery.max-age=3s",
                "--steadyflow.circuit.failure-threshold=100",
                "--steadyflow.circuit.defer-jitter=200ms",
                "--steadyflow.bulkhead.per-endpoint=1",
                "--steadyflow.bulkhead.defer=200ms",
                "--steadyflow.engine.retry.base=100ms",
                "--steadyflow.engine.retry.cap=500ms",
                "--steadyflow.engine.retry.max-attempts=20",
                "--steadyflow.http.request-timeout=15s");
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    @Test
    void aDeliveryHeldBackByAnOpenCircuitIsDeadLetteredAtMaxAgeWithoutARequest() {
        String key = app.newTenant("max-age-circuit");
        String name = "held-" + UUID.randomUUID();
        UUID endpoint = app.newReceiverEndpoint(key, name, List.of("to.held"));
        openCircuitForAnHour(endpoint);

        Instant posted = Instant.now();
        String eventId = eventId(app.postEvent(key, "ma-1", "to.held", "{}"));
        String deliveryId = awaitStatus(key, eventId, "DEAD_LETTERED");

        assertThat(Duration.between(posted, Instant.now()))
                .as("held back until max-age, not given up at once").isGreaterThan(MAX_AGE.minusSeconds(1));
        assertThat(attempts(key, deliveryId)).as("no request was made, so no attempt is logged").isEmpty();
        assertThat(app.receiver.received(name)).isEmpty();
        assertThat(lastError(deliveryId)).contains("held back longer than max-age").contains("circuit OPEN");
    }

    @Test
    void requeueRestartsTheClockAndTheDeliveryIsSentOnceTheCircuitCloses() throws Exception {
        String key = app.newTenant("max-age-requeue");
        String name = "requeue-held-" + UUID.randomUUID();
        UUID endpoint = app.newReceiverEndpoint(key, name, List.of("to.requeue"));
        openCircuitForAnHour(endpoint);
        String eventId = eventId(app.postEvent(key, "ma-2", "to.requeue", "{}"));
        String deliveryId = awaitStatus(key, eventId, "DEAD_LETTERED");

        // The circuit is still open. Measured from created_at, the delivery would be dead-lettered again at
        // its first claim; measured from the requeue, it is held back for another max-age.
        Instant requeued = Instant.now();
        assertThat(requeue(key, deliveryId).status()).isEqualTo(202);
        Thread.sleep(1000);
        assertThat(status(key, eventId)).as("held back again, not given up at once").isEqualTo("PENDING");
        awaitStatus(key, eventId, "DEAD_LETTERED");
        assertThat(Duration.between(requeued, Instant.now())).isGreaterThan(MAX_AGE.minusSeconds(1));
        assertThat(app.jdbc.sql("SELECT requeued_at IS NOT NULL FROM webhook.delivery WHERE id = :id")
                .param("id", UUID.fromString(deliveryId)).query(Boolean.class).single()).isTrue();

        app.jdbc.sql("DELETE FROM webhook.endpoint_circuit WHERE endpoint_id = :id").param("id", endpoint).update();
        assertThat(requeue(key, deliveryId).status()).isEqualTo(202);
        awaitStatus(key, eventId, "DELIVERED");
        assertThat(attempts(key, deliveryId).valueStream().map(a -> a.get("http_status").asInt()).toList())
                .containsExactly(200);
        assertThat(app.receiver.applied(name)).containsExactly(eventId);
    }

    @Test
    void aDeliveryHeldBackByAFullBulkheadIsDeadLetteredAtMaxAge() {
        String key = app.newTenant("max-age-bulkhead");
        String name = "hanging-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("to.hang"));
        app.receiver.setMode(name, TestReceiver.Mode.HANG);  // answers 200 after 8 s, holding the only slot

        String first = eventId(app.postEvent(key, "ma-3", "to.hang", "{}"));
        String firstDelivery = delivery(key, first);
        WebhookTestApp.await("the first request to be in flight", WAIT, () -> attempts(key, firstDelivery).size() == 1);
        String second = eventId(app.postEvent(key, "ma-4", "to.hang", "{}"));

        String secondDelivery = awaitStatus(key, second, "DEAD_LETTERED");
        assertThat(attempts(key, secondDelivery)).isEmpty();
        assertThat(lastError(secondDelivery)).contains("held back longer than max-age").contains("bulkhead full");
        awaitStatus(key, first, "DELIVERED");
        assertThat(attempts(key, firstDelivery)).as("the request that was in flight is unaffected").hasSize(1);
    }

    @Test
    void aDeliveryOlderThanMaxAgeIsStillRetriedWhileNothingHoldsItBack() {
        String key = app.newTenant("max-age-retries");
        String name = "flaky-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("to.flaky"));
        app.receiver.setMode(name, TestReceiver.Mode.FAIL);
        String eventId = eventId(app.postEvent(key, "ma-5", "to.flaky", "{}"));
        String deliveryId = delivery(key, eventId);
        WebhookTestApp.await("a failed attempt", WAIT, () -> !attempts(key, deliveryId).isEmpty());

        app.jdbc.sql("UPDATE webhook.delivery SET created_at = now() - interval '1 hour' WHERE id = :id")
                .param("id", UUID.fromString(deliveryId)).update();
        app.receiver.setMode(name, TestReceiver.Mode.OK);

        awaitStatus(key, eventId, "DELIVERED");
        List<Integer> statuses = attempts(key, deliveryId).valueStream().map(a -> a.get("http_status").asInt()).toList();
        assertThat(statuses).as("max-age limits holding back, not retries").endsWith(200);
        assertThat(statuses.subList(0, statuses.size() - 1)).containsOnly(500);
    }

    private static void openCircuitForAnHour(UUID endpoint) {
        app.jdbc.sql("""
                INSERT INTO webhook.endpoint_circuit (endpoint_id, state, openings, open_until)
                VALUES (:id, 'OPEN', 1, now() + interval '1 hour')
                """).param("id", endpoint).update();
    }

    private static String lastError(String deliveryId) {
        UUID workflowId = app.jdbc.sql("SELECT workflow_id FROM webhook.delivery WHERE id = :id")
                .param("id", UUID.fromString(deliveryId)).query(UUID.class).single();
        WorkflowView view = app.context.getBean(WorkflowEngine.class).inspect(workflowId).orElseThrow();
        return view.steps().getFirst().lastError().orElse("");
    }

    private static WebhookTestApp.Reply requeue(String key, String deliveryId) {
        return app.send("POST", "/v1/deliveries/" + deliveryId + "/requeue", key, java.util.Map.of(), null);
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

    private static String status(String key, String eventId) {
        return app.get("/v1/events/" + eventId + "/deliveries", key).json().get(0).get("status").asString();
    }

    private static JsonNode attempts(String key, String deliveryId) {
        return app.get("/v1/deliveries/" + deliveryId + "/attempts", key).json();
    }

    private static String awaitStatus(String key, String eventId, String expected) {
        WebhookTestApp.await("event " + eventId + " to be " + expected, WAIT, () -> expected.equals(status(key, eventId)));
        return delivery(key, eventId);
    }
}

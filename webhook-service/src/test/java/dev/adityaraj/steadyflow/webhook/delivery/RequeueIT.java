package dev.adityaraj.steadyflow.webhook.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.adityaraj.steadyflow.chaos.receiver.TestReceiver;
import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** {@code POST /v1/deliveries/{id}/requeue} (F-5): a dead-lettered delivery gets a fresh set of attempts. */
class RequeueIT {

    private static final Duration WAIT = Duration.ofSeconds(15);
    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        app = WebhookTestApp.get();
    }

    @Test
    void aDeadLetteredDeliveryIsDeliveredAfterTheReceiverIsFixedAndItIsRequeued() {
        String key = app.newTenant("requeue-ok");
        String name = "requeue-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("*"));
        app.receiver.setMode(name, TestReceiver.Mode.FAIL);
        String eventId = app.postEvent(key, "rq-1", "a.b", "{\"n\":1}").json().get("event_id").asString();
        String deliveryId = awaitStatus(key, eventId, "DEAD_LETTERED");

        app.receiver.setMode(name, TestReceiver.Mode.OK);
        WebhookTestApp.Reply requeued = requeue(key, deliveryId);

        assertThat(requeued.status()).isEqualTo(202);
        assertThat(requeued.json().get("id").asString()).isEqualTo(deliveryId);
        assertThat(requeued.json().get("status").asString()).isEqualTo("PENDING");
        awaitStatus(key, eventId, "DELIVERED");
        // max-attempts is 3 in the test app. Attempt numbers carry on after the requeue.
        JsonNode attempts = app.get("/v1/deliveries/" + deliveryId + "/attempts", key).json();
        assertThat(attempts.valueStream().map(a -> a.get("attempt_no").asInt()).toList()).containsExactly(1, 2, 3, 4);
        assertThat(attempts.valueStream().map(a -> a.get("http_status").asInt()).toList()).containsExactly(500, 500, 500, 200);
        assertThat(app.receiver.applied(name)).as("the same event id, so the receiver can deduplicate").containsExactly(eventId);
    }

    @Test
    void onlyADeadLetteredDeliveryCanBeRequeued() {
        String key = app.newTenant("requeue-conflict");
        String name = "requeue-ok-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("*"));
        String eventId = app.postEvent(key, "rq-2", "a.b", "{}").json().get("event_id").asString();
        String deliveryId = awaitStatus(key, eventId, "DELIVERED");

        WebhookTestApp.Reply reply = requeue(key, deliveryId);

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.json().get("error").asString()).isEqualTo("conflict");
        assertThat(app.get("/v1/deliveries/" + deliveryId + "/attempts", key).json()).hasSize(1);
    }

    @Test
    void anotherTenantsOrAnUnknownDeliveryIs404() {
        String owner = app.newTenant("requeue-owner");
        String other = app.newTenant("requeue-other");
        String name = "requeue-iso-" + UUID.randomUUID();
        app.newReceiverEndpoint(owner, name, List.of("*"));
        app.receiver.setMode(name, TestReceiver.Mode.FAIL);
        String eventId = app.postEvent(owner, "rq-3", "a.b", "{}").json().get("event_id").asString();
        String deliveryId = awaitStatus(owner, eventId, "DEAD_LETTERED");

        assertThat(requeue(other, deliveryId).status()).isEqualTo(404);
        assertThat(requeue(owner, UUID.randomUUID().toString()).status()).isEqualTo(404);
        assertThat(app.get("/v1/deliveries/" + deliveryId, owner).json().get("status").asString()).isEqualTo("DEAD_LETTERED");
    }

    private static WebhookTestApp.Reply requeue(String key, String deliveryId) {
        return app.send("POST", "/v1/deliveries/" + deliveryId + "/requeue", key, Map.of(), null);
    }

    private static String awaitStatus(String key, String eventId, String status) {
        String[] id = new String[1];
        WebhookTestApp.await("delivery of " + eventId + " to reach " + status, WAIT, () -> {
            JsonNode delivery = app.get("/v1/events/" + eventId + "/deliveries", key).json().get(0);
            id[0] = delivery == null ? null : delivery.get("id").asString();
            return delivery != null && status.equals(delivery.get("status").asString());
        });
        return id[0];
    }
}

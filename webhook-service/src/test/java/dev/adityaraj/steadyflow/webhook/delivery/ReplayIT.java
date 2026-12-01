package dev.adityaraj.steadyflow.webhook.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import dev.adityaraj.steadyflow.chaos.receiver.TestReceiver;
import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * {@code POST /v1/deliveries/{id}/replay} (F-12, ADR 0028): a finished delivery is sent again as a new delivery,
 * with the same event ID.
 */
class ReplayIT {

    private static final Duration WAIT = Duration.ofSeconds(15);
    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        app = WebhookTestApp.get();
    }

    @Test
    void aDeliveredDeliveryIsSentAgainAsANewDeliveryWithTheSameEventId() {
        String key = app.newTenant("replay-ok");
        String name = "replay-" + UUID.randomUUID();
        UUID endpoint = app.newReceiverEndpoint(key, name, List.of("*"));
        String eventId = event(key, "rp-1");
        String original = awaitOnlyDelivery(key, eventId, "DELIVERED");

        WebhookTestApp.Reply reply = replay(key, original, "replay-1");

        assertThat(reply.status()).as(reply.body()).isEqualTo(202);
        String replayId = reply.json().get("id").asString();
        assertThat(replayId).isNotEqualTo(original);
        assertThat(reply.json().get("replay_of").asString()).isEqualTo(original);
        assertThat(reply.json().get("event_id").asString()).isEqualTo(eventId);
        assertThat(reply.json().get("endpoint_id").asString()).isEqualTo(endpoint.toString());
        assertThat(reply.json().get("status").asString()).isEqualTo("PENDING");
        awaitStatus(key, replayId, "DELIVERED");

        List<TestReceiver.Received> received = app.receiver.received(name);
        assertThat(received).extracting(TestReceiver.Received::webhookId).containsExactly(eventId, eventId);
        assertThat(received).allMatch(TestReceiver.Received::verified);
        assertThat(app.receiver.applied(name)).as("a receiver that deduplicates applies it once").containsExactly(eventId);
        assertThat(delivery(key, original).get("status").asString()).as("the original is unchanged").isEqualTo("DELIVERED");
        assertThat(delivery(key, original).get("replay_of").isNull()).isTrue();
    }

    @Test
    void aDeadLetteredDeliveryCanBeReplayedOnceTheEndpointIsFixed() {
        String key = app.newTenant("replay-dead");
        String name = "replay-dead-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("*"));
        app.receiver.setMode(name, TestReceiver.Mode.FAIL);
        String eventId = event(key, "rp-2");
        String original = awaitOnlyDelivery(key, eventId, "DEAD_LETTERED");

        app.receiver.setMode(name, TestReceiver.Mode.OK);
        String replayId = replay(key, original, "fixed").json().get("id").asString();

        awaitStatus(key, replayId, "DELIVERED");
        assertThat(app.get("/v1/deliveries/" + replayId + "/attempts", key).json())
                .as("a fresh retry budget: its own attempts, numbered from 1").singleElement()
                .satisfies(a -> assertThat(a.get("attempt_no").asInt()).isEqualTo(1));
        assertThat(delivery(key, original).get("status").asString()).isEqualTo("DEAD_LETTERED");
    }

    @Test
    void theSameIdempotencyKeyReturnsTheSameReplayAndAnotherKeyMakesAnother() {
        String key = app.newTenant("replay-key");
        String name = "replay-key-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("*"));
        String original = awaitOnlyDelivery(key, event(key, "rp-3"), "DELIVERED");

        WebhookTestApp.Reply first = replay(key, original, "once");
        WebhookTestApp.Reply again = replay(key, original, "once");
        WebhookTestApp.Reply other = replay(key, original, "twice");

        assertThat(again.status()).isEqualTo(202);
        assertThat(again.json().get("id").asString()).isEqualTo(first.json().get("id").asString());
        assertThat(other.json().get("id").asString()).isNotEqualTo(first.json().get("id").asString());
        awaitStatus(key, first.json().get("id").asString(), "DELIVERED");
        awaitStatus(key, other.json().get("id").asString(), "DELIVERED");
        assertThat(app.receiver.received(name)).as("the original and two replays").hasSize(3);
    }

    @Test
    void aReplayNeedsAnIdempotencyKey() {
        String key = app.newTenant("replay-nokey");
        String name = "replay-nokey-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("*"));
        String original = awaitOnlyDelivery(key, event(key, "rp-4"), "DELIVERED");

        WebhookTestApp.Reply reply = app.send("POST", "/v1/deliveries/" + original + "/replay", key, Map.of(), null);

        assertThat(reply.status()).isEqualTo(400);
        assertThat(replaysOf(original)).isZero();
    }

    @Test
    void aDeliveryStillInFlightCannotBeReplayed() {
        String key = app.newTenant("replay-busy");
        String name = "replay-busy-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("*"));
        app.receiver.setMode(name, TestReceiver.Mode.HANG);
        String eventId = event(key, "rp-5");
        String original = awaitOnlyDelivery(key, eventId, "PENDING");
        // The attempt row is written before the HTTP call; the receiver records a request only once it answers.
        WebhookTestApp.await("the delivery to be in flight", WAIT,
                () -> app.get("/v1/deliveries/" + original + "/attempts", key).json().size() == 1);

        WebhookTestApp.Reply reply = replay(key, original, "too-soon");

        assertThat(reply.status()).as(reply.body()).isEqualTo(409);
        assertThat(replaysOf(original)).isZero();
    }

    @Test
    void anotherTenantsOrAnUnknownDeliveryIs404() {
        String owner = app.newTenant("replay-owner");
        String other = app.newTenant("replay-other");
        String name = "replay-iso-" + UUID.randomUUID();
        app.newReceiverEndpoint(owner, name, List.of("*"));
        String original = awaitOnlyDelivery(owner, event(owner, "rp-6"), "DELIVERED");

        assertThat(replay(other, original, "k").status()).isEqualTo(404);
        assertThat(replay(owner, UUID.randomUUID().toString(), "k").status()).isEqualTo(404);
        assertThat(replaysOf(original)).isZero();
    }

    @Test
    void aDisabledOrDeletedEndpointIsNotReplayedTo() {
        String key = app.newTenant("replay-endpoint");
        String name = "replay-endpoint-" + UUID.randomUUID();
        UUID endpoint = app.newReceiverEndpoint(key, name, List.of("*"));
        String original = awaitOnlyDelivery(key, event(key, "rp-7"), "DELIVERED");

        app.send("PATCH", "/v1/endpoints/" + endpoint, key, Map.of(), "{\"enabled\":false}");
        WebhookTestApp.Reply disabled = replay(key, original, "while-disabled");
        app.send("DELETE", "/v1/endpoints/" + endpoint, key, Map.of(), null);
        WebhookTestApp.Reply deleted = replay(key, original, "after-delete");

        assertThat(disabled.status()).as(disabled.body()).isEqualTo(409);
        assertThat(deleted.status()).as(deleted.body()).isEqualTo(409);
        assertThat(replaysOf(original)).isZero();
    }

    @Test
    void aReplayOfAReplayPointsAtTheOneItReplayed() {
        String key = app.newTenant("replay-chain");
        String name = "replay-chain-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("*"));
        String original = awaitOnlyDelivery(key, event(key, "rp-8"), "DELIVERED");
        String first = replay(key, original, "a").json().get("id").asString();
        awaitStatus(key, first, "DELIVERED");

        WebhookTestApp.Reply second = replay(key, first, "b");

        assertThat(second.json().get("replay_of").asString()).isEqualTo(first);
    }

    @Test
    void aReplayWaitsForARequeueInProgressAndThenRefusesIt() throws Exception {
        String key = app.newTenant("replay-requeue");
        String name = "replay-requeue-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("*"));
        app.receiver.setMode(name, TestReceiver.Mode.FAIL);
        String original = awaitOnlyDelivery(key, event(key, "rp-9"), "DEAD_LETTERED");

        // A requeue in progress: its transaction has set the delivery back to PENDING and not yet committed.
        try (Connection requeue = app.context.getBean(DataSource.class).getConnection()) {
            requeue.setAutoCommit(false);
            try (PreparedStatement update = requeue.prepareStatement(
                    "UPDATE webhook.delivery SET status = 'PENDING', updated_at = now() WHERE id = CAST(? AS uuid)")) {
                update.setString(1, original);
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            CompletableFuture<WebhookTestApp.Reply> replay = CompletableFuture.supplyAsync(() -> replay(key, original, "racing"));
            Thread.sleep(500);
            assertThat(replay).as("the replay waits for the requeue's lock on the delivery").isNotDone();

            requeue.commit();
            WebhookTestApp.Reply reply = replay.get(10, TimeUnit.SECONDS);
            assertThat(reply.status()).as("it sees PENDING after the lock: " + reply.body()).isEqualTo(409);
        }
        assertThat(replaysOf(original)).isZero();
    }

    @Test
    void aReplayWaitsForRetentionAndIsRefusedIfRetentionDeletedTheEvent() throws Exception {
        String key = app.newTenant("replay-retention");
        String name = "replay-retention-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("*"));
        String eventId = event(key, "rp-10");
        String original = awaitOnlyDelivery(key, eventId, "DELIVERED");

        // Retention between its first lock and its commit: the event is locked, then the event and its delivery go.
        try (Connection retention = app.context.getBean(DataSource.class).getConnection()) {
            retention.setAutoCommit(false);
            try (PreparedStatement lock = retention.prepareStatement(
                    "SELECT id FROM webhook.event WHERE id = CAST(? AS uuid) FOR UPDATE")) {
                lock.setString(1, eventId);
                lock.executeQuery().close();
            }
            CompletableFuture<WebhookTestApp.Reply> replay = CompletableFuture.supplyAsync(() -> replay(key, original, "late"));
            Thread.sleep(500);
            assertThat(replay).as("the replay waits for retention's lock on the event").isNotDone();

            for (String delete : List.of(
                    "DELETE FROM webhook.delivery_attempt WHERE delivery_id IN (SELECT id FROM webhook.delivery WHERE event_id = CAST(? AS uuid))",
                    "DELETE FROM webhook.delivery WHERE event_id = CAST(? AS uuid)",
                    "DELETE FROM webhook.event WHERE id = CAST(? AS uuid)")) {
                try (PreparedStatement statement = retention.prepareStatement(delete)) {
                    statement.setString(1, eventId);
                    statement.executeUpdate();
                }
            }
            retention.commit();
            WebhookTestApp.Reply reply = replay.get(10, TimeUnit.SECONDS);
            assertThat(reply.status()).as(reply.body()).isEqualTo(409);
        }
        assertThat(app.jdbc.sql("SELECT count(*) FROM webhook.delivery WHERE event_id = CAST(:id AS uuid)")
                .param("id", eventId).query(Long.class).single()).isZero();
        assertThat(app.receiver.received(name)).as("only the original was ever sent").hasSize(1);
    }

    private static String event(String key, String idempotencyKey) {
        return app.postEvent(key, idempotencyKey, "a.b", "{\"n\":1}").json().get("event_id").asString();
    }

    private static WebhookTestApp.Reply replay(String key, String deliveryId, String idempotencyKey) {
        return app.send("POST", "/v1/deliveries/" + deliveryId + "/replay", key,
                Map.of("Idempotency-Key", idempotencyKey), null);
    }

    private static JsonNode delivery(String key, String deliveryId) {
        return app.get("/v1/deliveries/" + deliveryId, key).json();
    }

    private static long replaysOf(String deliveryId) {
        return app.jdbc.sql("SELECT count(*) FROM webhook.delivery WHERE replay_of = CAST(:id AS uuid)")
                .param("id", deliveryId).query(Long.class).single();
    }

    private static void awaitStatus(String key, String deliveryId, String status) {
        WebhookTestApp.await("delivery " + deliveryId + " to reach " + status, WAIT,
                () -> status.equals(delivery(key, deliveryId).get("status").asString()));
    }

    /** Waits for the event's one delivery to reach {@code status} and returns its ID. */
    private static String awaitOnlyDelivery(String key, String eventId, String status) {
        String[] id = new String[1];
        WebhookTestApp.await("delivery of " + eventId + " to reach " + status, WAIT, () -> {
            JsonNode delivery = app.get("/v1/events/" + eventId + "/deliveries", key).json().get(0);
            id[0] = delivery == null ? null : delivery.get("id").asString();
            return delivery != null && status.equals(delivery.get("status").asString());
        });
        return id[0];
    }
}

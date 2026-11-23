package dev.adityaraj.steadyflow.webhook.endpoint;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR 0025: rotating an endpoint's signing secret. The test receiver accepts a request if any {@code v1,}
 * signature verifies with the one secret it holds, as a Standard Webhooks receiver does.
 */
class SecretRotationIT {

    private static final Duration WAIT = Duration.ofSeconds(15);
    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        app = WebhookTestApp.get();
    }

    /** An endpoint pointing at the test receiver under {@code name}, with the receiver holding its first secret. */
    private record Endpoint(String key, String name, String id, String firstSecret) {
    }

    @Test
    void duringTheGracePeriodEachRequestIsSignedWithBothSecretsSoAReceiverHoldingEitherAcceptsIt() {
        Endpoint endpoint = newEndpoint("rotate-both");
        JsonNode rotated = rotate(endpoint, null);
        String second = rotated.get("secret").asString();
        assertThat(second).startsWith("whsec_").isNotEqualTo(endpoint.firstSecret());

        JsonNode secrets = rotated.get("secrets");
        assertThat(secrets).hasSize(2);
        assertThat(secrets.get(0).get("expires_at").isNull()).as("the new secret is current").isTrue();
        Instant oldExpiry = Instant.parse(secrets.get(1).get("expires_at").asString());
        assertThat(oldExpiry).as("the old one ends after the default grace, 24h")
                .isBetween(Instant.now().plus(Duration.ofHours(23)), Instant.now().plus(Duration.ofHours(25)));
        assertThat(rotated.toString()).as("only the new secret's value is returned").doesNotContain(endpoint.firstSecret());

        // The receiver still holds the first secret.
        assertDelivered(endpoint, "both-1");
        // The receiver has moved to the new one.
        app.receiver.setSecret(endpoint.name(), second);
        assertDelivered(endpoint, "both-2");
    }

    @Test
    void aGraceOfZeroEndsTheOldSecretAtOnceForALeakedSecret() {
        Endpoint endpoint = newEndpoint("rotate-leaked");
        JsonNode rotated = rotate(endpoint, "{\"grace_seconds\":0}");
        assertThat(rotated.get("secrets")).hasSize(1);

        // The receiver holds only the leaked secret, so it rejects the request: signature rejected, 401.
        String eventId = app.postEvent(endpoint.key(), "leaked-1", "a.b", "{}").json().get("event_id").asString();
        String deliveryId = app.get("/v1/events/" + eventId + "/deliveries", endpoint.key()).json().get(0).get("id").asString();
        WebhookTestApp.await("a rejected attempt", WAIT, () -> app.get("/v1/deliveries/" + deliveryId + "/attempts",
                endpoint.key()).json().valueStream().anyMatch(a -> a.get("http_status").asInt() == 401));
        assertThat(app.receiver.received(endpoint.name())).allMatch(r -> !r.verified());

        app.receiver.setSecret(endpoint.name(), rotated.get("secret").asString());
        assertDelivered(endpoint, "leaked-2");
    }

    @Test
    void aRotationNeverExtendsAnOlderDeadlineAndTheLimitOnActiveSecretsHolds() {
        Endpoint endpoint = newEndpoint("rotate-limit");
        JsonNode first = rotate(endpoint, "{\"grace_seconds\":3600}");
        String firstExpiry = first.get("secrets").get(1).get("expires_at").asString();

        // A retried rotation, say after a lost response: the oldest secret keeps its one-hour deadline.
        JsonNode second = rotate(endpoint, null);
        assertThat(second.get("secrets")).hasSize(3);
        assertThat(second.get("secrets").get(2).get("expires_at").asString()).isEqualTo(firstExpiry);

        WebhookTestApp.Reply refused = rotateReply(endpoint, null);
        assertThat(refused.status()).as(refused.body()).isEqualTo(409);
        assertThat(refused.json().get("message").asString()).contains("at most 3").contains("grace_seconds 0");
        assertThat(secretRows(endpoint)).as("the refused rotation changed nothing").isEqualTo(3);
        assertThat(app.jdbc.sql("SELECT count(*) FROM webhook.endpoint_secret WHERE endpoint_id = :id AND expires_at IS NULL")
                .param("id", UUID.fromString(endpoint.id())).query(Long.class).single()).isEqualTo(1L);

        JsonNode reset = rotate(endpoint, "{\"grace_seconds\":0}");
        assertThat(reset.get("secrets")).as("a grace of zero is always allowed").hasSize(1);
        app.receiver.setSecret(endpoint.name(), reset.get("secret").asString());
        assertDelivered(endpoint, "limit-1");
    }

    @Test
    void theGraceMustBeWithinTheConfiguredMaximum() {
        Endpoint endpoint = newEndpoint("rotate-invalid");
        assertThat(rotateReply(endpoint, "{\"grace_seconds\":-1}").status()).isEqualTo(400);
        WebhookTestApp.Reply tooLong = rotateReply(endpoint, "{\"grace_seconds\":86401}");
        assertThat(tooLong.status()).isEqualTo(400);
        assertThat(tooLong.json().get("message").asString()).contains("between 0 and 86400");
        assertThat(secretRows(endpoint)).isEqualTo(1);
    }

    @Test
    void anotherTenantsOrADeletedEndpointIsNotFound() {
        Endpoint endpoint = newEndpoint("rotate-owner");
        String other = app.newTenant("rotate-other");
        assertThat(app.send("POST", "/v1/endpoints/" + endpoint.id() + "/secrets/rotate", other, Map.of(), null).status())
                .isEqualTo(404);
        assertThat(secretRows(endpoint)).isEqualTo(1);

        assertThat(app.send("DELETE", "/v1/endpoints/" + endpoint.id(), endpoint.key(), Map.of(), null).status()).isEqualTo(204);
        assertThat(rotateReply(endpoint, null).status()).isEqualTo(404);
    }

    @Test
    void concurrentRotationsLeaveExactlyOneCurrentSecret() throws Exception {
        // Without the endpoint row lock, two rotations can each miss the other's new secret.
        Endpoint endpoint = newEndpoint("rotate-race");
        int threads = 8;
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    go.await();
                    return rotateReply(endpoint, "{\"grace_seconds\":0}").status();
                }));
            }
            go.countDown();
            for (Future<Integer> result : results) {
                assertThat(result.get()).isEqualTo(200);
            }
        }
        JsonNode last = rotate(endpoint, "{\"grace_seconds\":0}");
        assertThat(last.get("secrets")).hasSize(1);
        assertThat(app.jdbc.sql("""
                SELECT count(*) FROM webhook.endpoint_secret
                WHERE endpoint_id = :id AND (expires_at IS NULL OR expires_at > now())
                """).param("id", UUID.fromString(endpoint.id())).query(Long.class).single()).isEqualTo(1L);
        assertThat(secretRows(endpoint)).isEqualTo(threads + 2);
    }

    private static Endpoint newEndpoint(String name) {
        String key = app.newTenant(name);
        String receiverName = name + "-" + UUID.randomUUID();
        WebhookTestApp.Reply created = app.createEndpoint(key, app.receiver.url(receiverName), List.of("*"));
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        String secret = created.json().get("secret").asString();
        app.receiver.setSecret(receiverName, secret);
        return new Endpoint(key, receiverName, created.json().get("id").asString(), secret);
    }

    private static WebhookTestApp.Reply rotateReply(Endpoint endpoint, String body) {
        return app.send("POST", "/v1/endpoints/" + endpoint.id() + "/secrets/rotate", endpoint.key(), Map.of(), body);
    }

    private static JsonNode rotate(Endpoint endpoint, String body) {
        WebhookTestApp.Reply reply = rotateReply(endpoint, body);
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
        return reply.json();
    }

    private static long secretRows(Endpoint endpoint) {
        return app.jdbc.sql("SELECT count(*) FROM webhook.endpoint_secret WHERE endpoint_id = :id")
                .param("id", UUID.fromString(endpoint.id())).query(Long.class).single();
    }

    private static void assertDelivered(Endpoint endpoint, String idempotencyKey) {
        String eventId = app.postEvent(endpoint.key(), idempotencyKey, "a.b", "{}").json().get("event_id").asString();
        WebhookTestApp.await("event " + eventId + " delivered", WAIT, () -> {
            JsonNode delivery = app.get("/v1/events/" + eventId + "/deliveries", endpoint.key()).json().get(0);
            return delivery != null && "DELIVERED".equals(delivery.get("status").asString());
        });
        assertThat(app.receiver.received(endpoint.name()).stream().filter(r -> r.webhookId().equals(eventId)))
                .as("the receiver verified the signature").anyMatch(r -> r.verified());
    }
}

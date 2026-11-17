package dev.adityaraj.steadyflow.webhook.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** {@code POST /v1/events}: idempotency (S-10), validation, the size cap, and fan-out (F-16, ADR 0009). */
class IngestIT {

    private static final int MAX_PAYLOAD = 262144;
    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        app = WebhookTestApp.get();
    }

    @Test
    void sameKeyAndBodyReturnsTheSameEventAndADifferentBodyIs409() {
        String key = app.newTenant("ingest-idem");
        app.createEndpoint(key, "https://example.com/a", List.of("*"));

        WebhookTestApp.Reply first = app.postEvent(key, "order-42", "order.created", "{\"id\":42}");
        WebhookTestApp.Reply again = app.postEvent(key, "order-42", "order.created", "{\"id\":42}");
        assertThat(first.status()).isEqualTo(202);
        assertThat(again.status()).isEqualTo(202);
        assertThat(again.json().get("event_id").asString()).isEqualTo(first.json().get("event_id").asString());
        assertThat(again.json().get("deliveries").asInt()).isEqualTo(1);

        assertThat(app.postEvent(key, "order-42", "order.created", "{\"id\":43}").status()).isEqualTo(409);
        assertThat(app.postEvent(key, "order-42", "order.updated", "{\"id\":42}").status())
                .as("the event type is part of the request too").isEqualTo(409);
        assertThat(app.postEvent(key, "order-42", "order.created", "{\"id\": 42}").status())
                .as("bytes are compared, not JSON meaning: whitespace differs").isEqualTo(409);

        UUID eventId = UUID.fromString(first.json().get("event_id").asString());
        assertThat(app.jdbc.sql("SELECT count(*) FROM webhook.delivery WHERE event_id = :id")
                .param("id", eventId).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void fanOutReachesOnlyEnabledUndeletedSubscribedEndpoints() {
        String key = app.newTenant("ingest-fanout");
        String exact = id(app.createEndpoint(key, "https://example.com/exact", List.of("invoice.paid", "user.created")));
        String wildcard = id(app.createEndpoint(key, "https://example.com/all", List.of("*")));
        app.createEndpoint(key, "https://example.com/other", List.of("user.created"));
        String disabled = id(app.createEndpoint(key, "https://example.com/disabled", List.of("invoice.paid")));
        app.send("PATCH", "/v1/endpoints/" + disabled, key, Map.of(), "{\"enabled\":false}");
        String deleted = id(app.createEndpoint(key, "https://example.com/deleted", List.of("invoice.paid")));
        app.send("DELETE", "/v1/endpoints/" + deleted, key, Map.of(), null);
        String otherTenant = app.newTenant("ingest-fanout-other");
        app.createEndpoint(otherTenant, "https://example.com/theirs", List.of("*"));

        WebhookTestApp.Reply accepted = app.postEvent(key, "inv-1", "invoice.paid", "{}");
        assertThat(accepted.json().get("deliveries").asInt()).isEqualTo(2);

        String eventId = accepted.json().get("event_id").asString();
        List<String> targets = app.get("/v1/events/" + eventId + "/deliveries", key).json().valueStream()
                .map(d -> d.get("endpoint_id").asString()).toList();
        assertThat(targets).containsExactlyInAnyOrder(exact, wildcard);
    }

    @Test
    void eachDeliveryHasItsWorkflowRunAndFirstTaskFromTheSameCommit() {
        String key = app.newTenant("ingest-outbox");
        String endpoint = id(app.createEndpoint(key, "https://example.com/a", List.of("*")));
        String eventId = app.postEvent(key, "o-1", "a.b", "{}").json().get("event_id").asString();

        UUID workflowId = app.jdbc.sql("SELECT workflow_id FROM webhook.delivery WHERE event_id = :id")
                .param("id", UUID.fromString(eventId)).query(UUID.class).single();
        String idempotencyKey = app.jdbc.sql("SELECT idempotency_key FROM engine.workflow_run WHERE id = :id")
                .param("id", workflowId).query(String.class).single();
        assertThat(idempotencyKey).isEqualTo("delivery:" + eventId + ":" + endpoint);
    }

    @Test
    void anEventWithNoSubscribersIsStillAccepted() {
        String key = app.newTenant("ingest-none");
        WebhookTestApp.Reply reply = app.postEvent(key, "n-1", "nobody.listens", "[1,2,3]");
        assertThat(reply.status()).isEqualTo(202);
        assertThat(reply.json().get("deliveries").asInt()).isZero();
    }

    @Test
    void rejectsMissingOrInvalidHeadersAndBodies() {
        String key = app.newTenant("ingest-invalid");
        assertThat(app.send("POST", "/v1/events", key, Map.of("Event-Type", "a.b"), "{}").status())
                .as("no Idempotency-Key").isEqualTo(400);
        assertThat(app.send("POST", "/v1/events", key, Map.of("Idempotency-Key", "k"), "{}").status())
                .as("no Event-Type").isEqualTo(400);
        assertThat(app.postEvent(key, "k", "Invoice.Paid", "{}").status()).isEqualTo(400);
        assertThat(app.postEvent(key, "k", "a.b", "not json").status()).isEqualTo(400);
        assertThat(app.postEvent(key, "k", "a.b", "{} {}").status()).as("trailing content").isEqualTo(400);
        assertThat(app.send("POST", "/v1/events", key, Map.of("Idempotency-Key", "k", "Event-Type", "a.b"), null).status())
                .as("empty body").isEqualTo(400);
        assertThat(app.get("/v1/events/" + UUID.randomUUID(), key).status()).isEqualTo(404);
    }

    @Test
    void acceptsExactly256KbAndRejectsOneByteMoreWith413() {
        String key = app.newTenant("ingest-size");
        byte[] atLimit = jsonOfSize(MAX_PAYLOAD);
        byte[] overLimit = jsonOfSize(MAX_PAYLOAD + 1);
        Map<String, String> headers = Map.of("Idempotency-Key", "big-1", "Event-Type", "a.b");
        assertThat(app.sendBytes("POST", "/v1/events", key, headers, atLimit).status()).isEqualTo(202);
        WebhookTestApp.Reply tooBig = app.sendBytes("POST", "/v1/events", key,
                Map.of("Idempotency-Key", "big-2", "Event-Type", "a.b"), overLimit);
        assertThat(tooBig.status()).isEqualTo(413);
        assertThat(tooBig.json().get("error").asString()).isEqualTo("payload_too_large");
    }

    @Test
    void storesTheExactBytesSent() {
        String key = app.newTenant("ingest-bytes");
        String body = "{ \"b\" : 2,\n  \"a\": 1 }";
        String eventId = app.postEvent(key, "bytes-1", "a.b", body).json().get("event_id").asString();
        byte[] stored = app.jdbc.sql("SELECT payload FROM webhook.event WHERE id = :id")
                .param("id", UUID.fromString(eventId)).query(byte[].class).single();
        assertThat(new String(stored, StandardCharsets.UTF_8)).isEqualTo(body);
    }

    private static byte[] jsonOfSize(int size) {
        String prefix = "{\"p\":\"";
        String suffix = "\"}";
        return (prefix + "x".repeat(size - prefix.length() - suffix.length()) + suffix).getBytes(StandardCharsets.UTF_8);
    }

    private static String id(WebhookTestApp.Reply reply) {
        return reply.json().get("id").asString();
    }
}

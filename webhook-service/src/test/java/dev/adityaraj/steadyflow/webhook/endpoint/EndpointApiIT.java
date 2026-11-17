package dev.adityaraj.steadyflow.webhook.endpoint;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Endpoint CRUD (F-7) and its validation. */
class EndpointApiIT {

    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        app = WebhookTestApp.get();
    }

    @Test
    void createReturnsTheSecretOnceThenReadsNeverDo() {
        String key = app.newTenant("ep-crud");
        WebhookTestApp.Reply created = app.createEndpoint(key, "https://example.com/hooks", List.of("invoice.paid", "invoice.paid"));
        assertThat(created.status()).isEqualTo(201);
        assertThat(created.json().get("secret").asString()).startsWith("whsec_");
        assertThat(created.json().get("event_types")).hasSize(1);

        String id = created.json().get("id").asString();
        WebhookTestApp.Reply read = app.get("/v1/endpoints/" + id, key);
        assertThat(read.status()).isEqualTo(200);
        assertThat(read.json().has("secret")).isFalse();
        assertThat(app.get("/v1/endpoints", key).body()).doesNotContain(created.json().get("secret").asString());
    }

    @Test
    void patchChangesOnlyTheGivenFields() {
        String key = app.newTenant("ep-patch");
        String id = app.createEndpoint(key, "https://example.com/a", List.of("a.b")).json().get("id").asString();

        WebhookTestApp.Reply patched = app.send("PATCH", "/v1/endpoints/" + id, key, Map.of(), "{\"enabled\":false}");
        assertThat(patched.status()).isEqualTo(200);
        assertThat(patched.json().get("enabled").asBoolean()).isFalse();
        assertThat(patched.json().get("url").asString()).isEqualTo("https://example.com/a");

        patched = app.send("PATCH", "/v1/endpoints/" + id, key, Map.of(),
                "{\"url\":\"http://example.com/b\",\"event_types\":[\"*\"]}");
        assertThat(patched.json().get("url").asString()).isEqualTo("http://example.com/b");
        assertThat(patched.json().get("event_types").get(0).asString()).isEqualTo("*");
        assertThat(patched.json().get("enabled").asBoolean()).isFalse();
    }

    @Test
    void deleteHidesTheEndpointButKeepsItsRow() {
        String key = app.newTenant("ep-delete");
        String id = app.createEndpoint(key, "https://example.com/a", List.of("*")).json().get("id").asString();
        assertThat(app.send("DELETE", "/v1/endpoints/" + id, key, Map.of(), null).status()).isEqualTo(204);
        assertThat(app.get("/v1/endpoints/" + id, key).status()).isEqualTo(404);
        assertThat(app.send("DELETE", "/v1/endpoints/" + id, key, Map.of(), null).status()).isEqualTo(404);
        assertThat(app.jdbc.sql("SELECT count(*) FROM webhook.endpoint WHERE id = :id AND deleted_at IS NOT NULL")
                .param("id", UUID.fromString(id)).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void rejectsBadUrlsAndEventTypes() {
        String key = app.newTenant("ep-invalid");
        assertThat(app.createEndpoint(key, "ftp://example.com", List.of("*")).status()).isEqualTo(400);
        assertThat(app.createEndpoint(key, "/relative", List.of("*")).status()).isEqualTo(400);
        assertThat(app.createEndpoint(key, "https://user:pass@example.com", List.of("*")).status()).isEqualTo(400);
        assertThat(app.createEndpoint(key, "https://example.com", List.of()).status()).isEqualTo(400);
        assertThat(app.createEndpoint(key, "https://example.com", List.of("Invoice.Paid")).status()).isEqualTo(400);
        assertThat(app.createEndpoint(key, "https://example.com", List.of("invoice.*")).status()).isEqualTo(400);
        assertThat(app.get("/v1/endpoints/not-a-uuid", key).status()).isEqualTo(400);
    }
}

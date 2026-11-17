package dev.adityaraj.steadyflow.webhook.endpoint;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Another tenant's resources return 404, never 403, so their existence isn't leaked (design.md section 6.1). */
class TenantIsolationIT {

    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        app = WebhookTestApp.get();
    }

    @Test
    void tenantAGets404ForTenantBsEndpoint() {
        String a = app.newTenant("iso-a");
        String b = app.newTenant("iso-b");
        UUID endpoint = app.newReceiverEndpoint(b, "iso-" + UUID.randomUUID(), List.of("*"));
        String path = "/v1/endpoints/" + endpoint;

        assertThat(app.get(path, a).status()).isEqualTo(404);
        assertThat(app.send("PATCH", path, a, Map.of(), "{\"enabled\":false}").status()).isEqualTo(404);
        assertThat(app.send("DELETE", path, a, Map.of(), null).status()).isEqualTo(404);
        assertThat(app.get("/v1/endpoints", a).json()).isEmpty();

        // B still sees its endpoint, unchanged by A's attempts.
        WebhookTestApp.Reply own = app.get(path, b);
        assertThat(own.status()).isEqualTo(200);
        assertThat(own.json().get("enabled").asBoolean()).isTrue();
    }

    @Test
    void tenantAGets404ForTenantBsEventsAndDeliveries() {
        String a = app.newTenant("iso-a2");
        String b = app.newTenant("iso-b2");
        String receiverName = "iso-" + UUID.randomUUID();
        app.newReceiverEndpoint(b, receiverName, List.of("*"));
        UUID event = UUID.fromString(app.postEvent(b, "k1", "order.created", "{}").json().get("event_id").asString());
        WebhookTestApp.Reply deliveries = app.get("/v1/events/" + event + "/deliveries", b);
        String delivery = deliveries.json().get(0).get("id").asString();

        assertThat(app.get("/v1/events/" + event, a).status()).isEqualTo(404);
        assertThat(app.get("/v1/events/" + event + "/deliveries", a).status()).isEqualTo(404);
        assertThat(app.get("/v1/deliveries/" + delivery, a).status()).isEqualTo(404);
        assertThat(app.get("/v1/deliveries/" + delivery + "/attempts", a).status()).isEqualTo(404);
        assertThat(app.get("/v1/deliveries", a).json()).isEmpty();

        // The same idempotency key belongs to each tenant separately.
        assertThat(app.postEvent(a, "k1", "order.created", "{}").json().get("event_id").asString())
                .isNotEqualTo(event.toString());
        WebhookTestApp.await("B's delivery", Duration.ofSeconds(10), () -> !app.receiver.applied(receiverName).isEmpty());
    }
}

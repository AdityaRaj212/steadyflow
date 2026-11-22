package dev.adityaraj.steadyflow.webhook.outbound;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import dev.adityaraj.steadyflow.engine.WorkflowEngine;
import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR 0018 end to end. The shared test app allowlists loopback (where the test receiver listens) and
 * example.com (so endpoint tests need no network), and nothing else, as production would.
 */
class OutboundPolicyIT {

    private static final Duration WAIT = Duration.ofSeconds(15);
    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        app = WebhookTestApp.get();
    }

    @Test
    void anEndpointPointingAtAnInternalAddressCannotBeSaved() {
        String key = app.newTenant("ssrf-save");

        assertRefused(app.createEndpoint(key, "http://169.254.169.254/latest/meta-data/", List.of("*")), "link-local");
        assertRefused(app.createEndpoint(key, "http://10.0.0.5:5432/", List.of("*")), "private");
        assertRefused(app.createEndpoint(key, "http://[fd00:ec2::254]/", List.of("*")), "unique local");
        // 10.0.0.1 written as one number. (Loopback is allowlisted here, so 2130706433 would pass.)
        assertRefused(app.createEndpoint(key, "http://167772161/", List.of("*")), "private");
        assertRefused(app.createEndpoint(key, "https://nowhere.invalid/hook", List.of("*")), "could not be resolved");
        assertThat(app.get("/v1/endpoints", key).json()).as("nothing was stored").isEmpty();
    }

    @Test
    void anEndpointCannotBeMovedToAnInternalAddress() {
        String key = app.newTenant("ssrf-patch");
        String id = app.createEndpoint(key, "https://example.com/hook", List.of("*")).json().get("id").asString();

        assertRefused(app.send("PATCH", "/v1/endpoints/" + id, key, Map.of(), "{\"url\":\"http://192.168.1.1/admin\"}"), "private");
        assertThat(app.get("/v1/endpoints/" + id, key).json().get("url").asString()).isEqualTo("https://example.com/hook");
    }

    @Test
    void theAddressIsCheckedAgainBeforeEachSendAndARefusedDeliveryIsDeadLetteredWithoutARequest() {
        String key = app.newTenant("ssrf-send");
        String name = "recheck-" + UUID.randomUUID();
        UUID endpoint = app.newReceiverEndpoint(key, name, List.of("*"));
        // DNS can change after the endpoint is saved. Here the stored URL changes behind the API's back.
        app.jdbc.sql("UPDATE webhook.endpoint SET url = 'http://10.1.2.3:9/hook' WHERE id = :id").param("id", endpoint).update();

        String eventId = app.postEvent(key, "ssrf-1", "a.b", "{}").json().get("event_id").asString();
        JsonNode delivery = awaitStatus(key, eventId, "DEAD_LETTERED");

        String deliveryId = delivery.get("id").asString();
        assertThat(app.get("/v1/deliveries/" + deliveryId + "/attempts", key).json()).as("no request was made").isEmpty();
        UUID workflowId = app.jdbc.sql("SELECT workflow_id FROM webhook.delivery WHERE id = :id")
                .param("id", UUID.fromString(deliveryId)).query(UUID.class).single();
        String error = app.context.getBean(WorkflowEngine.class).inspect(workflowId).orElseThrow()
                .steps().getFirst().lastError().orElse("");
        assertThat(error).contains("destination not allowed").contains("10.1.2.3").contains("private");
    }

    @Test
    void aRedirectIsNotFollowed() throws Exception {
        String key = app.newTenant("ssrf-redirect");
        String target = "redirect-target-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, target, List.of("unused.type"));
        AtomicInteger redirects = new AtomicInteger();
        HttpServer redirector = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        redirector.createContext("/", exchange -> {
            redirects.incrementAndGet();
            exchange.getResponseHeaders().add("Location", app.receiver.url(target));
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        redirector.start();
        try {
            String url = "http://127.0.0.1:" + redirector.getAddress().getPort() + "/hook";
            assertThat(app.createEndpoint(key, url, List.of("redirect.test")).status()).isEqualTo(201);

            String eventId = app.postEvent(key, "ssrf-2", "redirect.test", "{}").json().get("event_id").asString();
            JsonNode delivery = awaitStatus(key, eventId, "DEAD_LETTERED");

            JsonNode attempts = app.get("/v1/deliveries/" + delivery.get("id").asString() + "/attempts", key).json();
            assertThat(attempts.valueStream().map(a -> a.get("http_status").asInt()).toList())
                    .as("a 302 is a failed delivery, retried like any other").containsOnly(302).hasSize(3);
            assertThat(redirects.get()).isEqualTo(3);
            assertThat(app.receiver.received(target)).as("the Location was never requested").isEmpty();
        } finally {
            redirector.stop(0);
        }
    }

    private static void assertRefused(WebhookTestApp.Reply reply, String reason) {
        assertThat(reply.status()).as(reply.body()).isEqualTo(400);
        assertThat(reply.json().get("error").asString()).isEqualTo("invalid_request");
        assertThat(reply.json().get("message").asString()).contains(reason);
    }

    private static JsonNode awaitStatus(String key, String eventId, String status) {
        JsonNode[] delivery = new JsonNode[1];
        WebhookTestApp.await("event " + eventId + " to be " + status, WAIT, () -> {
            delivery[0] = app.get("/v1/events/" + eventId + "/deliveries", key).json().get(0);
            return delivery[0] != null && status.equals(delivery[0].get("status").asString());
        });
        return delivery[0];
    }
}

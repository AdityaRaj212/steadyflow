package dev.adityaraj.steadyflow.webhook.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;

import dev.adityaraj.steadyflow.chaos.receiver.TestReceiver;
import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/** End to end inside one JVM: ingest, a worker delivers, the receiver verifies, the delivery log records it. */
class DeliveryIT {

    private static final Duration WAIT = Duration.ofSeconds(15);
    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        app = WebhookTestApp.get();
    }

    @Test
    void anEventReachesTheReceiverWithAValidSignatureAndTheLogShowsTheAttempt() {
        String key = app.newTenant("deliver-ok");
        String name = "ok-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("invoice.paid"));
        String body = "{\"invoice\":\"in_1\",\"amount\":1200}";

        String eventId = app.postEvent(key, "in_1", "invoice.paid", body).json().get("event_id").asString();
        String deliveryId = awaitStatus(key, eventId, "DELIVERED").get("id").asString();

        List<TestReceiver.Received> received = app.receiver.received(name);
        assertThat(received).singleElement().satisfies(r -> {
            assertThat(r.verified()).as("receiver verified the signature itself").isTrue();
            assertThat(r.webhookId()).as("webhook-id is the event id").isEqualTo(eventId);
            assertThat(r.bodyBytes()).isEqualTo(body.length());
        });

        JsonNode attempts = app.get("/v1/deliveries/" + deliveryId + "/attempts", key).json();
        assertThat(attempts).hasSize(1);
        assertThat(attempts.get(0).get("attempt_no").asInt()).isEqualTo(1);
        assertThat(attempts.get(0).get("http_status").asInt()).isEqualTo(200);
        assertThat(attempts.get(0).get("finished").asBoolean()).isTrue();
        assertThat(attempts.get(0).get("response_snippet").asString()).isEqualTo("ok");
    }

    @Test
    void aFailingReceiverIsRetriedWithTheSameEventIdUntilItRecovers() {
        String key = app.newTenant("deliver-retry");
        String name = "retry-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("*"));
        app.receiver.setMode(name, TestReceiver.Mode.FAIL);

        String eventId = app.postEvent(key, "r-1", "a.b", "{}").json().get("event_id").asString();
        String deliveryId = awaitStatus(key, eventId, "RETRYING").get("id").asString();
        app.receiver.setMode(name, TestReceiver.Mode.OK);
        awaitStatus(key, eventId, "DELIVERED");

        assertThat(app.receiver.received(name)).extracting(TestReceiver.Received::webhookId).containsOnly(eventId);
        assertThat(app.receiver.applied(name)).containsExactly(eventId);
        JsonNode attempts = app.get("/v1/deliveries/" + deliveryId + "/attempts", key).json();
        assertThat(attempts.valueStream().map(a -> a.get("http_status").asInt()).toList())
                .startsWith(500).endsWith(200);
        assertThat(attempts.get(0).get("response_snippet").asString()).isEqualTo("failing on purpose");
    }

    @Test
    void aReceiverThatNeverRecoversIsDeadLetteredAfterMaxAttempts() {
        String key = app.newTenant("deliver-dead");
        String name = "dead-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("*"));
        app.receiver.setMode(name, TestReceiver.Mode.FAIL);

        String eventId = app.postEvent(key, "d-1", "a.b", "{}").json().get("event_id").asString();
        String deliveryId = awaitStatus(key, eventId, "DEAD_LETTERED").get("id").asString();

        // max-attempts is 3 in the test app.
        assertThat(app.get("/v1/deliveries/" + deliveryId + "/attempts", key).json()).hasSize(3);
        assertThat(app.get("/v1/deliveries?status=DEAD_LETTERED", key).json().valueStream()
                .map(d -> d.get("id").asString()).toList()).containsExactly(deliveryId);
    }

    @Test
    void aStepThatThrowsOnEveryAttemptDeadLettersTheDeliveryAlongWithItsRun() {
        // ADR 0033. A URL that URI.create rejects makes the real step throw before any request, on every attempt.
        // The API never stores such a URL, so it is written straight into the row.
        String key = app.newTenant("deliver-throws");
        UUID endpointId = app.newReceiverEndpoint(key, "throws-" + UUID.randomUUID(), List.of("*"));
        JdbcClient jdbc = JdbcClient.create(app.context.getBean(DataSource.class));
        jdbc.sql("UPDATE webhook.endpoint SET url = 'http://not a host/in' WHERE id = :id").param("id", endpointId).update();

        String eventId = app.postEvent(key, "t-1", "a.b", "{}").json().get("event_id").asString();
        UUID deliveryId = UUID.fromString(app.get("/v1/events/" + eventId + "/deliveries", key).json()
                .get(0).get("id").asString());
        String runStatus = "SELECT r.status FROM engine.workflow_run r JOIN webhook.delivery d ON d.workflow_id = r.id"
                + " WHERE d.id = :id";
        WebhookTestApp.await("the engine run to be dead-lettered", WAIT, () -> "DEAD_LETTERED".equals(
                jdbc.sql(runStatus).param("id", deliveryId).query(String.class).single()));

        // The no-result callback commits in the transaction that dead-letters the run, so no waiting here.
        assertThat(app.get("/v1/deliveries/" + deliveryId, key).json().get("status").asString())
                .as("the delivery agrees with its engine run").isEqualTo("DEAD_LETTERED");
        assertThat(app.get("/v1/deliveries/" + deliveryId + "/attempts", key).json())
                .as("it threw before any request, so no attempt row").isEmpty();
    }

    @Test
    void aWrongSecretIsRejectedByTheReceiverAndRetried() {
        String key = app.newTenant("deliver-badsig");
        String name = "badsig-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("*"));
        app.receiver.setSecret(name, SigningSecret.generate().display());

        String eventId = app.postEvent(key, "s-1", "a.b", "{}").json().get("event_id").asString();
        awaitStatus(key, eventId, "RETRYING");
        assertThat(app.receiver.received(name)).allSatisfy(r -> assertThat(r.verified()).isFalse());
    }

    @Test
    void anUnreachableEndpointRecordsTheConnectionError() {
        String key = app.newTenant("deliver-unreachable");
        // Port 1 on localhost: nothing listens, so the connection is refused at once.
        String endpoint = app.createEndpoint(key, "http://localhost:1/hook", List.of("*")).json().get("id").asString();

        String eventId = app.postEvent(key, "u-1", "a.b", "{}").json().get("event_id").asString();
        String deliveryId = awaitStatus(key, eventId, "RETRYING").get("id").asString();
        JsonNode attempt = app.get("/v1/deliveries/" + deliveryId + "/attempts", key).json().get(0);
        assertThat(attempt.get("http_status").isNull()).isTrue();
        assertThat(attempt.get("error").asString()).contains("ConnectException");
        assertThat(app.get("/v1/deliveries?endpoint_id=" + endpoint, key).json()).hasSize(1);
    }

    @Test
    void deliveryLogFiltersByTime() {
        String key = app.newTenant("deliver-time");
        app.createEndpoint(key, "https://example.com/a", List.of("*"));
        app.postEvent(key, "t-1", "a.b", "{}");
        assertThat(app.get("/v1/deliveries?from=2000-01-01T00:00:00Z", key).json()).hasSize(1);
        assertThat(app.get("/v1/deliveries?to=2000-01-01T00:00:00Z", key).json()).isEmpty();
        assertThat(app.get("/v1/deliveries?limit=0", key).status()).isEqualTo(400);
        assertThat(app.get("/v1/deliveries?status=NOPE", key).status()).isEqualTo(400);
    }

    private static JsonNode awaitStatus(String key, String eventId, String status) {
        JsonNode[] found = new JsonNode[1];
        WebhookTestApp.await("delivery of " + eventId + " to reach " + status, WAIT, () -> {
            JsonNode deliveries = app.get("/v1/events/" + eventId + "/deliveries", key).json();
            found[0] = deliveries.get(0);
            return found[0] != null && status.equals(found[0].get("status").asString());
        });
        return found[0];
    }
}

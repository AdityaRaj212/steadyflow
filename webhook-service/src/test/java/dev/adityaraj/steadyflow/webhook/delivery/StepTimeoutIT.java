package dev.adityaraj.steadyflow.webhook.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import dev.adityaraj.steadyflow.chaos.receiver.TestReceiver;
import dev.adityaraj.steadyflow.webhook.SteadyflowApplication;
import dev.adityaraj.steadyflow.webhook.auth.ApiKeys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * ADR 0023: when the engine's step timeout ends an attempt, the delivery log and the delivery's status still
 * follow the engine's decision. This needs a step timeout shorter than the HTTP timeout, so it runs its own
 * application instead of the shared test app.
 */
class StepTimeoutIT {

    private static final String OPERATOR_KEY = "timeout-operator-" + UUID.randomUUID();
    private static PostgreSQLContainer postgres;
    private static TestReceiver receiver;
    private static ConfigurableApplicationContext context;
    private static URI base;
    private static final HttpClient http = HttpClient.newHttpClient();
    private static final JsonMapper json = JsonMapper.builder().build();

    @BeforeAll
    static void start() {
        postgres = new PostgreSQLContainer("postgres:18.7");
        postgres.start();
        // HANG answers after 30s, far past the 1s step timeout.
        receiver = TestReceiver.start(0, Clock.systemUTC(), Duration.ofMinutes(5), Duration.ofSeconds(30));
        context = new SpringApplicationBuilder(SteadyflowApplication.class).run(
                "--server.port=0",
                "--management.server.port=0",
                "--steadyflow.roles=api,worker",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--steadyflow.operator.key-hash=" + HexFormat.of().formatHex(ApiKeys.sha256(OPERATOR_KEY)),
                "--steadyflow.engine.step-execution-timeout=1s",
                "--steadyflow.engine.interrupt-grace=1s",
                "--steadyflow.http.request-timeout=20s",
                "--steadyflow.engine.retry.base=100ms",
                "--steadyflow.engine.retry.max-attempts=2",
                "--steadyflow.worker.poll-interval-min=20ms",
                "--steadyflow.worker.poll-interval-max=100ms",
                // The test receiver listens on localhost, which the outbound URL policy refuses (ADR 0018).
                "--steadyflow.outbound.allowlist=127.0.0.0/8,::1");
        base = URI.create("http://localhost:" + context.getEnvironment().getRequiredProperty("local.server.port"));
    }

    @AfterAll
    static void stop() {
        context.close();
        receiver.close();
        postgres.stop();
    }

    @Test
    void timedOutAttemptsAreFinishedInTheLogAndTheLastOneDeadLettersTheDelivery() throws Exception {
        String key = send("POST", "/admin/v1/tenants", OPERATOR_KEY, "{\"name\":\"timeouts\"}", null)
                .get("api_key").asString();
        String name = "timeout-" + UUID.randomUUID();
        JsonNode endpoint = send("POST", "/v1/endpoints", key,
                "{\"url\":\"" + receiver.url(name) + "\",\"event_types\":[\"*\"]}", null);
        receiver.setSecret(name, endpoint.get("secret").asString());
        receiver.setMode(name, TestReceiver.Mode.HANG);

        String eventId = send("POST", "/v1/events", key, "{}", "timeout-1").get("event_id").asString();
        String deliveryId = send("GET", "/v1/events/" + eventId + "/deliveries", key, null, null).get(0).get("id").asString();

        Instant deadline = Instant.now().plusSeconds(30);
        while (!"DEAD_LETTERED".equals(send("GET", "/v1/deliveries/" + deliveryId, key, null, null).get("status").asString())) {
            assertThat(Instant.now()).as("delivery dead-lettered within 30s").isBefore(deadline);
            Thread.sleep(50);
        }
        JsonNode attempts = send("GET", "/v1/deliveries/" + deliveryId + "/attempts", key, null, null);
        assertThat(attempts.valueStream().map(a -> a.get("attempt_no").asInt()).toList()).containsExactly(1, 2);
        assertThat(attempts.valueStream().map(a -> a.get("finished").asBoolean()).toList())
                .as("each attempt's row was finished by the handler's hook").containsExactly(true, true);
        assertThat(attempts.valueStream().map(a -> a.get("error").asString()).toList())
                .containsExactly("step execution timeout", "step execution timeout");
    }

    private static JsonNode send(String method, String path, String key, String body, String idempotencyKey)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + key)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey).header("Event-Type", "a.b");
        }
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(method + " " + path + ": " + response.body()).isBetween(200, 299);
        return json.readTree(response.body());
    }
}

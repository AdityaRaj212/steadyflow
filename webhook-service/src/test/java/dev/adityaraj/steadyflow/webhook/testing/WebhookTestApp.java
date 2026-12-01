package dev.adityaraj.steadyflow.webhook.testing;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import dev.adityaraj.steadyflow.chaos.receiver.TestReceiver;
import dev.adityaraj.steadyflow.webhook.SteadyflowApplication;
import dev.adityaraj.steadyflow.webhook.auth.ApiKeys;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * One running application (api and worker roles), one PostgreSQL 18 container and one test receiver,
 * shared by every webhook integration test in the JVM. Tests isolate themselves by creating their own
 * tenants and receiver endpoint names rather than truncating tables under a running worker.
 */
public final class WebhookTestApp {

    public static final String OPERATOR_KEY = "operator-key-for-tests-" + UUID.randomUUID();

    /** A response with its parsed JSON body (or null when the body is empty). */
    public record Reply(int status, JsonNode json, String body, java.net.http.HttpHeaders headers) {
    }

    private static WebhookTestApp instance;

    public final ConfigurableApplicationContext context;
    public final TestReceiver receiver;
    public final JdbcClient jdbc;
    private final PostgreSQLContainer postgres;
    private final URI base;
    private final URI managementBase;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final JsonMapper json = JsonMapper.builder().build();
    private boolean closed;

    private WebhookTestApp(Duration receiverHang, String... extraArgs) {
        // Keep in step with deploy/docker-compose.yml.
        postgres = new PostgreSQLContainer("postgres:18.7");
        postgres.start();
        receiver = TestReceiver.start(0, Clock.systemUTC(), Duration.ofMinutes(5), receiverHang);
        String operatorHash = HexFormat.of().formatHex(ApiKeys.sha256(OPERATOR_KEY));
        Map<String, String> args = new java.util.LinkedHashMap<>();
        for (String arg : List.of(
                "--server.port=0",
                // Health and metrics have a port of their own (ADR 0026); random here, so test apps can coexist.
                "--management.server.port=0",
                "--steadyflow.roles=api,worker",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--steadyflow.operator.key-hash=" + operatorHash,
                // Fast enough for tests to watch retries happen.
                "--steadyflow.engine.retry.base=200ms",
                "--steadyflow.engine.retry.max-attempts=3",
                "--steadyflow.worker.poll-interval-min=20ms",
                "--steadyflow.worker.poll-interval-max=100ms",
                "--steadyflow.http.request-timeout=2s",
                // Small batches, so range replay tests cross batch boundaries with a handful of deliveries.
                "--steadyflow.replay.batch-size=2",
                "--steadyflow.replay.batch-pause=20ms",
                // Tests poll every 25 ms and share one client address, so the defaults would limit them.
                // Rate-limit tests set their own limits in an isolated app.
                "--steadyflow.ratelimit.ingest-rate=100000",
                "--steadyflow.ratelimit.ingest-burst=100000",
                "--steadyflow.ratelimit.management-rate=100000",
                "--steadyflow.ratelimit.management-burst=100000",
                "--steadyflow.ratelimit.auth-failure-rate=100000",
                "--steadyflow.ratelimit.auth-failure-burst=100000",
                // The test receiver listens on localhost. example.com is what endpoint tests register, and
                // allowlisting it by name means they need no DNS. Everything else meets the real policy.
                "--steadyflow.outbound.allowlist=127.0.0.0/8,::1,example.com")) {
            put(args, arg);
        }
        // A test's own settings replace these by key. Passing a key twice would not override: Spring binds
        // repeated command-line options as one comma-separated value.
        for (String arg : extraArgs) {
            put(args, arg);
        }
        // Command-line arguments outrank application.yaml (see ApplicationStartupIT).
        context = new SpringApplicationBuilder(SteadyflowApplication.class).run(
                args.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toArray(String[]::new));
        jdbc = context.getBean(JdbcClient.class);
        base = URI.create("http://localhost:" + context.getEnvironment().getRequiredProperty("local.server.port"));
        managementBase = URI.create("http://localhost:" + context.getEnvironment().getRequiredProperty("local.management.port"));
        Runtime.getRuntime().addShutdownHook(new Thread(this::close));
    }

    private static void put(Map<String, String> args, String arg) {
        int eq = arg.indexOf('=');
        args.put(arg.substring(0, eq), arg.substring(eq + 1));
    }

    public static synchronized WebhookTestApp get() {
        if (instance == null) {
            instance = new WebhookTestApp(Duration.ofSeconds(30));
        }
        return instance;
    }

    /**
     * A separate application, database and receiver for a test class that needs other settings, such as
     * {@code --steadyflow.circuit.failure-threshold=2}. The caller closes it.
     */
    public static WebhookTestApp isolated(Duration receiverHang, String... settings) {
        return new WebhookTestApp(receiverHang, settings);
    }

    /** Creates a tenant through the operator API and returns its first API key. */
    public String newTenant(String name) {
        Reply reply = send("POST", "/admin/v1/tenants", OPERATOR_KEY, Map.of(), "{\"name\":\"" + name + "\"}");
        if (reply.status() != 201) {
            throw new AssertionError("tenant creation failed: " + reply);
        }
        return reply.json().get("api_key").asString();
    }

    /** Creates an endpoint pointing at the test receiver under {@code receiverName}, and configures its secret there. */
    public UUID newReceiverEndpoint(String apiKey, String receiverName, List<String> eventTypes) {
        Reply reply = createEndpoint(apiKey, receiver.url(receiverName), eventTypes);
        if (reply.status() != 201) {
            throw new AssertionError("endpoint creation failed: " + reply);
        }
        receiver.setSecret(receiverName, reply.json().get("secret").asString());
        return UUID.fromString(reply.json().get("id").asString());
    }

    public Reply createEndpoint(String apiKey, String url, List<String> eventTypes) {
        String types = String.join(",", eventTypes.stream().map(t -> "\"" + t + "\"").toList());
        return send("POST", "/v1/endpoints", apiKey, Map.of(), "{\"url\":\"" + url + "\",\"event_types\":[" + types + "]}");
    }

    public Reply postEvent(String apiKey, String idempotencyKey, String eventType, String body) {
        return send("POST", "/v1/events", apiKey, Map.of("Idempotency-Key", idempotencyKey, "Event-Type", eventType), body);
    }

    public Reply get(String path, String apiKey) {
        return send("GET", path, apiKey, Map.of(), null);
    }

    /** A GET on the management port, where health and metrics are served. */
    public Reply management(String path) {
        return exchange(managementBase, "GET", path, null, Map.of(), null);
    }

    /**
     * One statistic of a meter, read through Actuator: COUNT for a counter or timer, MAX or TOTAL_TIME for a
     * timer, VALUE for a gauge. {@code tags} are {@code key:value} pairs and select one series.
     */
    public double metric(String name, String statistic, String... tags) {
        StringBuilder path = new StringBuilder("/actuator/metrics/").append(name);
        for (int i = 0; i < tags.length; i++) {
            path.append(i == 0 ? '?' : '&').append("tag=").append(tags[i]);
        }
        Reply reply = management(path.toString());
        if (reply.status() != 200) {
            throw new AssertionError("no meter " + path + ": " + reply.status() + " " + reply.body());
        }
        return reply.json().get("measurements").valueStream()
                .filter(m -> statistic.equals(m.get("statistic").asString()))
                .mapToDouble(m -> m.get("value").asDouble())
                .findFirst()
                .orElseThrow(() -> new AssertionError("meter " + name + " has no " + statistic + ": " + reply.body()));
    }

    public Reply send(String method, String path, String bearer, Map<String, String> headers, String body) {
        return sendBytes(method, path, bearer, headers, body == null ? null : body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public Reply sendBytes(String method, String path, String bearer, Map<String, String> headers, byte[] body) {
        return exchange(base, method, path, bearer, headers, body);
    }

    private Reply exchange(URI root, String method, String path, String bearer, Map<String, String> headers, byte[] body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(root.resolve(path)).timeout(Duration.ofSeconds(10))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        if (bearer != null) {
            request.header("Authorization", "Bearer " + bearer);
        }
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        headers.forEach(request::header);
        try {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            String text = response.body();
            JsonNode node = text == null || text.isBlank() ? null : json.readTree(text);
            return new Reply(response.statusCode(), node, text, response.headers());
        } catch (Exception e) {
            throw new AssertionError(method + " " + path + " failed", e);
        }
    }

    /** Polls until the condition holds, failing after the timeout. Hand-written instead of adding Awaitility. */
    public static void await(String what, Duration timeout, BooleanSupplier condition) {
        Instant deadline = Instant.now().plus(timeout);
        while (!condition.getAsBoolean()) {
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("timed out after " + timeout + " waiting for " + what);
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted waiting for " + what, e);
            }
        }
    }

    /** Idempotent: the shutdown hook may call it again after a test already did. */
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        context.close();
        receiver.close();
        postgres.stop();
    }
}

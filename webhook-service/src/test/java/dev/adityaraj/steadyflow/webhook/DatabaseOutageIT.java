package dev.adityaraj.steadyflow.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.auth.ApiKeys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * S-7: while PostgreSQL is stopped, the API answers 503 (retry later), never 2xx and never a bare 500.
 * This test stops its own database, so it gets its own application instead of the shared test app.
 */
class DatabaseOutageIT {

    private static final String OPERATOR_KEY = "outage-operator-" + UUID.randomUUID();
    private static PostgreSQLContainer postgres;
    private static ConfigurableApplicationContext context;
    private static URI base;
    private static final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void start() {
        postgres = new PostgreSQLContainer("postgres:18.7");
        postgres.start();
        context = new SpringApplicationBuilder(SteadyflowApplication.class).run(
                "--server.port=0",
                "--management.server.port=0",
                "--steadyflow.roles=api",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--steadyflow.operator.key-hash=" + HexFormat.of().formatHex(ApiKeys.sha256(OPERATOR_KEY)),
                // Give up on a connection quickly, so each request below fails fast.
                "--spring.datasource.hikari.connection-timeout=1000");
        base = URI.create("http://localhost:" + context.getEnvironment().getRequiredProperty("local.server.port"));
    }

    @AfterAll
    static void stop() {
        context.close();
        postgres.stop();
    }

    @Test
    void everyRouteThatNeedsTheDatabaseAnswers503WhileItIsDown() throws Exception {
        HttpResponse<String> created = send("POST", "/admin/v1/tenants", OPERATOR_KEY, "{\"name\":\"outage\"}", null);
        assertThat(created.statusCode()).isEqualTo(201);
        String tenantKey = created.body().replaceAll(".*\"api_key\":\"([^\"]+)\".*", "$1");
        assertThat(send("GET", "/v1/endpoints", tenantKey, null, null).statusCode()).isEqualTo(200);

        // Stop the server process but keep the container, as when PostgreSQL restarts.
        postgres.getDockerClient().stopContainerCmd(postgres.getContainerId()).exec();

        HttpResponse<String> ingest = send("POST", "/v1/events", tenantKey, "{}", "outage-1");
        assertThat(ingest.statusCode()).as("never acknowledge an event that wasn't stored").isEqualTo(503);
        assertThat(ingest.body()).contains("\"error\":\"service_unavailable\"");
        // Authentication itself reads the database, in the filter, before any controller runs.
        assertThat(send("GET", "/v1/endpoints", tenantKey, null, null).statusCode()).isEqualTo(503);
        assertThat(send("POST", "/admin/v1/tenants", OPERATOR_KEY, "{\"name\":\"during-outage\"}", null).statusCode())
                .as("the operator key needs no database, but creating a tenant does").isEqualTo(503);
    }

    private static HttpResponse<String> send(String method, String path, String key, String body, String idempotencyKey)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + key)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey).header("Event-Type", "a.b");
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}

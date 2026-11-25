package dev.adityaraj.steadyflow.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;

import dev.adityaraj.steadyflow.engine.WorkflowEngine;
import dev.adityaraj.steadyflow.worker.Worker;
import dev.adityaraj.steadyflow.webhook.config.Role;
import dev.adityaraj.steadyflow.webhook.config.SteadyflowProperties;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Boots the real application, once per role, against a real PostgreSQL 18.
 *
 * <p>The application is started with {@link SpringApplicationBuilder} instead of {@code @SpringBootTest}
 * because each case needs a different {@code steadyflow.roles} value and an explicit start and stop.
 */
class ApplicationStartupIT {

    // Keep in step with deploy/docker-compose.yml.
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7");

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @BeforeAll
    static void startPostgres() {
        POSTGRES.start();
    }

    @AfterAll
    static void stopPostgres() {
        POSTGRES.stop();
    }

    @ParameterizedTest(name = "roles={0}")
    @CsvSource(delimiter = ';', value = {
            "api;        true;  false",
            "worker;     false; true",
            "api,worker; true;  true"
    })
    void startsAndReportsHealthyForEachRole(String roles, boolean api, boolean worker) throws Exception {
        try (ConfigurableApplicationContext context = start(roles)) {
            SteadyflowProperties properties = context.getBean(SteadyflowProperties.class);
            assertThat(properties.has(Role.API)).isEqualTo(api);
            assertThat(properties.has(Role.WORKER)).isEqualTo(worker);
            assertThat(context.getBeanProvider(WorkflowEngine.class).getIfAvailable())
                    .as("the engine is available to every role").isNotNull();
            Worker workerBean = context.getBeanProvider(Worker.class).getIfAvailable();
            if (worker) {
                assertThat(workerBean).as("worker role runs a Worker").isNotNull();
                assertThat(workerBean.isRunning()).isTrue();
            } else {
                assertThat(workerBean).as("api role runs no Worker").isNull();
            }

            HttpResponse<String> health = get(context, "/actuator/health");
            assertThat(health.statusCode()).as("health response: %s", health.body()).isEqualTo(200);
            assertThat(health.body()).contains("\"status\":\"UP\"");
        }
    }

    @Test
    void migratesEachSchemaWithItsOwnHistoryEngineFirst() {
        try (ConfigurableApplicationContext context = start("api,worker")) {
            JdbcClient jdbc = context.getBean(JdbcClient.class);

            Timestamp engineV1 = installedOn(jdbc, "engine", "1");
            Timestamp webhookV1 = installedOn(jdbc, "webhook", "1");
            assertThat(installedOn(jdbc, "engine", "2")).as("engine V2 (tables) applied").isNotNull();

            // now() is the transaction start time, so a strictly earlier timestamp means
            // the engine migration committed before the webhook migration began.
            assertThat(engineV1).isBefore(webhookV1);
        }
    }

    private static Timestamp installedOn(JdbcClient jdbc, String schema, String version) {
        // The schema name comes from this test, never from user input.
        return jdbc.sql("SELECT installed_on FROM " + schema + ".flyway_schema_history"
                        + " WHERE version = :version AND success")
                .param("version", version)
                .query(Timestamp.class)
                .single();
    }

    private static ConfigurableApplicationContext start(String roles) {
        // Passed as command-line arguments because they outrank application.yaml.
        // SpringApplicationBuilder.properties(...) would set defaults, which application.yaml overrides.
        return new SpringApplicationBuilder(SteadyflowApplication.class).run(
                "--server.port=0",
                "--management.server.port=0",
                "--steadyflow.roles=" + roles,
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword());
    }

    private static HttpResponse<String> get(ConfigurableApplicationContext context, String path) throws Exception {
        // Health is served on the management port (ADR 0026).
        String port = context.getEnvironment().getRequiredProperty("local.management.port");
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }
}

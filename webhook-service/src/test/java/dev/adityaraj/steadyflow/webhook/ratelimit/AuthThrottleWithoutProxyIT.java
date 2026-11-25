package dev.adityaraj.steadyflow.webhook.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;

import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * With the default settings no proxy is trusted, so {@code X-Forwarded-For} is ignored: a client can't escape
 * the failed-authentication throttle by claiming a new address in a header (ADR 0017). Its own app, because
 * it blocks localhost.
 */
class AuthThrottleWithoutProxyIT {

    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        app = WebhookTestApp.isolated(Duration.ofSeconds(30),
                "--steadyflow.ratelimit.auth-failure-rate=0.01",
                "--steadyflow.ratelimit.auth-failure-burst=3");
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    @Test
    void aSpoofedForwardedForHeaderDoesNotEscapeTheThrottle() {
        String key = app.newTenant("spoofer");
        for (int i = 0; i < 3; i++) {
            assertThat(app.send("GET", "/v1/endpoints", "sf_nosuchkey_" + i, Map.of(), null).status()).isEqualTo(401);
        }

        assertThat(app.send("GET", "/v1/endpoints", "sf_nosuchkey_3", Map.of("X-Forwarded-For", "198.51.100.77"), null)
                .status()).isEqualTo(429);
        assertThat(app.send("GET", "/v1/endpoints", key, Map.of(), null).status()).isEqualTo(429);
        assertThat(app.management("/actuator/health").status()).as("health stays reachable from a throttled address")
                .isEqualTo(200);
    }
}

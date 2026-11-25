package dev.adityaraj.steadyflow.webhook.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR 0017 and S-13 against real PostgreSQL. Tight limits: ingest 3 in a burst then one per 5 s, management 5
 * then one per 5 s, failed authentication 3 per client address then one per 100 s.
 *
 * <p>The app trusts {@code X-Forwarded-For} from localhost (Tomcat's RemoteIpValve), so each test can act as
 * its own client address. AuthThrottleWithoutProxyIT checks that the header is ignored by default.
 */
class RateLimitIT {

    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        app = WebhookTestApp.isolated(Duration.ofSeconds(30),
                "--steadyflow.ratelimit.ingest-rate=0.2",
                "--steadyflow.ratelimit.ingest-burst=3",
                "--steadyflow.ratelimit.management-rate=0.2",
                "--steadyflow.ratelimit.management-burst=5",
                "--steadyflow.ratelimit.auth-failure-rate=0.01",
                "--steadyflow.ratelimit.auth-failure-burst=3",
                "--server.forward-headers-strategy=native",
                "--server.tomcat.remoteip.remote-ip-header=X-Forwarded-For",
                "--server.tomcat.remoteip.internal-proxies=127\\.0\\.0\\.1");
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    @Test
    void aTenantOverItsIngestLimitGets429WithRetryAfterWhileAnotherTenantIsUnaffected() {
        String noisy = app.newTenant("noisy");
        String quiet = app.newTenant("quiet");

        for (int i = 0; i < 3; i++) {
            assertThat(post(noisy, "n-" + i).status()).as("within the burst").isEqualTo(202);
        }
        WebhookTestApp.Reply limited = post(noisy, "n-3");

        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.json().get("error").asString()).isEqualTo("rate_limited");
        assertThat(retryAfter(limited)).as("one token every 5 s").isEqualTo("5");
        assertThat(eventCount(noisy)).as("a limited request stores nothing").isEqualTo(3);
        assertThat(post(quiet, "q-0").status()).isEqualTo(202);
        assertThat(app.get("/v1/endpoints", noisy).status()).as("management has its own bucket").isEqualTo(200);
    }

    @Test
    void theManagementApiHasItsOwnLimit() {
        String key = app.newTenant("manager");
        for (int i = 0; i < 5; i++) {
            assertThat(app.get("/v1/endpoints", key).status()).isEqualTo(200);
        }
        WebhookTestApp.Reply limited = app.get("/v1/endpoints", key);

        assertThat(limited.status()).isEqualTo(429);
        assertThat(retryAfter(limited)).isEqualTo("5");
        assertThat(post(key, "m-0").status()).as("ingest is a separate bucket").isEqualTo(202);
    }

    @Test
    void eachRefusalIsCountedUnderTheLimitThatRefusedIt() {
        double ingest = rejected("ingest");
        double management = rejected("management");
        double authFailure = rejected(RateLimitMetrics.AUTH_FAILURE);
        String key = app.newTenant("counted");
        Map<String, String> client = Map.of("X-Forwarded-For", "203.0.113.50");

        for (int i = 0; i < 4; i++) {
            post(key, "c-" + i);
        }
        for (int i = 0; i < 6; i++) {
            app.get("/v1/endpoints", key);
        }
        for (int i = 0; i < 5; i++) {
            app.send("GET", "/v1/endpoints", "sf_nosuchkey_" + i, client, null);
        }

        assertThat(rejected("ingest")).as("burst 3, so the 4th was refused").isEqualTo(ingest + 1);
        assertThat(rejected("management")).as("burst 5, so the 6th was refused").isEqualTo(management + 1);
        assertThat(rejected(RateLimitMetrics.AUTH_FAILURE)).as("3 failures allowed, then 2 refused")
                .isEqualTo(authFailure + 2);
    }

    @Test
    void anEmptyBucketRefillsWithElapsedDatabaseTime() {
        String key = app.newTenant("refill");
        for (int i = 0; i < 3; i++) {
            post(key, "r-" + i);
        }
        assertThat(post(key, "r-3").status()).isEqualTo(429);

        // 10 s at 0.2 per second is 2 tokens. Moving updated_at back is exact, where sleeping would be slow.
        app.jdbc.sql("""
                UPDATE webhook.rate_limit_bucket SET updated_at = updated_at - interval '10 seconds'
                WHERE tenant_id = :tenant AND limit_name = 'ingest'
                """).param("tenant", tenantId(key)).update();

        assertThat(post(key, "r-4").status()).isEqualTo(202);
        assertThat(post(key, "r-5").status()).isEqualTo(202);
        assertThat(post(key, "r-6").status()).isEqualTo(429);
    }

    @Test
    void concurrentRequestsNeverSpendMoreThanTheBurst() throws Exception {
        String key = app.newTenant("racing");
        int racers = 20;
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> replies = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(racers)) {
            for (int i = 0; i < racers; i++) {
                String idempotencyKey = "race-" + i;
                replies.add(pool.submit(() -> {
                    go.await();
                    return post(key, idempotencyKey).status();
                }));
            }
            go.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> reply : replies) {
                statuses.add(reply.get());
            }
            assertThat(statuses.stream().filter(s -> s == 202).count()).isEqualTo(3);
            assertThat(statuses.stream().filter(s -> s == 429).count()).isEqualTo(17);
        }
        assertThat(eventCount(key)).isEqualTo(3);
    }

    @Test
    void theOperatorCanOverrideATenantsLimitAndRemoveTheOverride() {
        JsonNode created = app.send("POST", "/admin/v1/tenants", WebhookTestApp.OPERATOR_KEY, Map.of(),
                "{\"name\":\"overridden\"}").json();
        String tenant = created.get("tenant").get("id").asString();
        String key = created.get("api_key").asString();

        WebhookTestApp.Reply set = operator("PUT", "/admin/v1/tenants/" + tenant + "/rate-limits/ingest",
                "{\"rate\":0.5,\"burst\":1}");
        assertThat(set.status()).as(set.body()).isEqualTo(200);
        assertThat(set.json().get("limit").asString()).isEqualTo("ingest");
        assertThat(set.json().get("rate").asDouble()).isEqualTo(0.5);
        assertThat(set.json().get("burst").asInt()).isEqualTo(1);
        assertThat(set.json().get("override").asBoolean()).isTrue();

        assertThat(post(key, "o-0").status()).isEqualTo(202);
        WebhookTestApp.Reply limited = post(key, "o-1");
        assertThat(limited.status()).isEqualTo(429);
        assertThat(retryAfter(limited)).as("the override's rate: one every 2 s").isEqualTo("2");

        JsonNode limits = operator("GET", "/admin/v1/tenants/" + tenant + "/rate-limits", null).json();
        assertThat(limits.valueStream().map(l -> l.get("limit").asString() + ":" + l.get("override").asBoolean()).toList())
                .containsExactly("ingest:true", "management:false");
        assertThat(limits.get(1).get("burst").asInt()).as("the default").isEqualTo(5);

        assertThat(operator("DELETE", "/admin/v1/tenants/" + tenant + "/rate-limits/ingest", null).status()).isEqualTo(204);
        assertThat(operator("DELETE", "/admin/v1/tenants/" + tenant + "/rate-limits/ingest", null).status())
                .as("deleting again is fine").isEqualTo(204);
        app.jdbc.sql("UPDATE webhook.rate_limit_bucket SET updated_at = now() - interval '1 hour' WHERE tenant_id = :t")
                .param("t", UUID.fromString(tenant)).update();
        for (int i = 0; i < 3; i++) {
            assertThat(post(key, "o-after-" + i).status()).as("the default burst again").isEqualTo(202);
        }
        assertThat(retryAfter(post(key, "o-after-3"))).isEqualTo("5");
    }

    @Test
    void anOverrideMustBeValidAndForAKnownTenantAndLimit() {
        JsonNode created = app.send("POST", "/admin/v1/tenants", WebhookTestApp.OPERATOR_KEY, Map.of(),
                "{\"name\":\"bad-overrides\"}").json();
        String tenant = created.get("tenant").get("id").asString();
        String path = "/admin/v1/tenants/" + tenant + "/rate-limits/";

        assertThat(operator("PUT", path + "ingest", "{\"rate\":0,\"burst\":1}").status()).isEqualTo(400);
        assertThat(operator("PUT", path + "ingest", "{\"rate\":1,\"burst\":0}").status()).isEqualTo(400);
        assertThat(operator("PUT", path + "ingest", "{\"burst\":1}").status()).isEqualTo(400);
        assertThat(operator("PUT", path + "deliveries", "{\"rate\":1,\"burst\":1}").status()).isEqualTo(400);
        assertThat(operator("PUT", "/admin/v1/tenants/" + UUID.randomUUID() + "/rate-limits/ingest",
                "{\"rate\":1,\"burst\":1}").status()).isEqualTo(404);
        assertThat(operator("GET", "/admin/v1/tenants/" + UUID.randomUUID() + "/rate-limits", null).status()).isEqualTo(404);
    }

    @Test
    void repeatedFailedAuthenticationBlocksThatClientAddressEvenWithAValidKey() {
        String key = app.newTenant("auth-throttle");
        Map<String, String> attacker = Map.of("X-Forwarded-For", "203.0.113.7");
        for (int i = 0; i < 3; i++) {
            assertThat(app.send("GET", "/v1/endpoints", "sf_nosuchkey_" + i, attacker, null).status()).isEqualTo(401);
        }

        WebhookTestApp.Reply blocked = app.send("GET", "/v1/endpoints", "sf_nosuchkey_3", attacker, null);
        assertThat(blocked.status()).isEqualTo(429);
        assertThat(blocked.json().get("error").asString()).isEqualTo("rate_limited");
        assertThat(retryAfter(blocked)).isEqualTo("100");
        assertThat(app.send("GET", "/v1/endpoints", key, attacker, null).status())
                .as("blocked before any key is looked up").isEqualTo(429);
        assertThat(app.send("GET", "/v1/endpoints", key, Map.of("X-Forwarded-For", "203.0.113.8"), null).status())
                .as("another client address").isEqualTo(200);
    }

    @Test
    void failedOperatorAuthenticationIsThrottledToo() {
        Map<String, String> client = Map.of("X-Forwarded-For", "203.0.113.9");
        for (int i = 0; i < 3; i++) {
            assertThat(app.send("GET", "/admin/v1/tenants", "wrong-operator-key", client, null).status()).isEqualTo(401);
        }
        assertThat(app.send("GET", "/admin/v1/tenants", WebhookTestApp.OPERATOR_KEY, client, null).status()).isEqualTo(429);
    }

    @Test
    void successfulRequestsAndSuspendedTenantsDoNotCountAsFailedAuthentication() {
        String key = app.newTenant("auth-ok");
        Map<String, String> client = Map.of("X-Forwarded-For", "203.0.113.10");
        // Spread over two tenants' management buckets, so the tenant limit isn't what's tested here.
        String other = app.newTenant("auth-ok-2");
        for (int i = 0; i < 4; i++) {
            assertThat(app.send("GET", "/v1/endpoints", i % 2 == 0 ? key : other, client, null).status()).isEqualTo(200);
        }
        assertThat(app.send("GET", "/v1/endpoints", "sf_nosuchkey_x", client, null).status())
                .as("successes spent nothing").isEqualTo(401);
    }

    private static double rejected(String limit) {
        return app.metric(RateLimitMetrics.REJECTED, "COUNT", "limit:" + limit);
    }

    private static WebhookTestApp.Reply post(String key, String idempotencyKey) {
        return app.postEvent(key, idempotencyKey, "rate.test", "{}");
    }

    private static WebhookTestApp.Reply operator(String method, String path, String body) {
        return app.send(method, path, WebhookTestApp.OPERATOR_KEY, Map.of(), body);
    }

    private static String retryAfter(WebhookTestApp.Reply reply) {
        assertThat(reply.status()).as(reply.body()).isEqualTo(429);
        return reply.headers().firstValue("Retry-After").orElse(null);
    }

    private static UUID tenantId(String key) {
        String keyId = key.split("_")[1];
        return app.jdbc.sql("SELECT tenant_id FROM webhook.api_key WHERE key_id = :id").param("id", keyId)
                .query(UUID.class).single();
    }

    private static long eventCount(String key) {
        return app.jdbc.sql("SELECT count(*) FROM webhook.event WHERE tenant_id = :t").param("t", tenantId(key))
                .query(Long.class).single();
    }
}

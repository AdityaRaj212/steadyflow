package dev.adityaraj.steadyflow.webhook.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** ADR 0008: who gets 401, who gets 403, and which keys reach which routes. */
class AuthenticationIT {

    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        app = WebhookTestApp.get();
    }

    @Test
    void aTenantKeyReachesTenantRoutes() {
        String key = app.newTenant("auth-ok");
        assertThat(app.get("/v1/endpoints", key).status()).isEqualTo(200);
    }

    @Test
    void missingMalformedUnknownAndWrongKeysGet401() {
        String key = app.newTenant("auth-wrong");
        String keyId = ApiKeys.parse(key).orElseThrow().keyId();
        assertThat(app.get("/v1/endpoints", null).status()).isEqualTo(401);
        assertThat(app.get("/v1/endpoints", "not-a-key").status()).isEqualTo(401);
        assertThat(app.get("/v1/endpoints", "sf_0000000000000000_unknown").status()).isEqualTo(401);
        assertThat(app.get("/v1/endpoints", "sf_" + keyId + "_wrong-secret").status()).isEqualTo(401);
        assertThat(app.send("GET", "/v1/endpoints", null, Map.of("Authorization", key), null).status())
                .as("the Bearer scheme is required").isEqualTo(401);
    }

    @Test
    void revokedAndExpiredKeysGet401() {
        String revoked = app.newTenant("auth-revoked");
        String expired = app.newTenant("auth-expired");
        // Set directly, to test authentication alone; the revocation and expiry APIs are in ApiKeyLifecycleIT.
        app.jdbc.sql("UPDATE webhook.api_key SET revoked_at = now() WHERE key_id = :id")
                .param("id", ApiKeys.parse(revoked).orElseThrow().keyId()).update();
        app.jdbc.sql("UPDATE webhook.api_key SET expires_at = now() - interval '1 second' WHERE key_id = :id")
                .param("id", ApiKeys.parse(expired).orElseThrow().keyId()).update();
        assertThat(app.get("/v1/endpoints", revoked).status()).isEqualTo(401);
        assertThat(app.get("/v1/endpoints", expired).status()).isEqualTo(401);
    }

    @Test
    void aSuspendedTenantGets403() {
        String key = app.newTenant("auth-suspended");
        app.jdbc.sql("UPDATE webhook.tenant SET status = 'SUSPENDED' WHERE id = "
                        + "(SELECT tenant_id FROM webhook.api_key WHERE key_id = :id)")
                .param("id", ApiKeys.parse(key).orElseThrow().keyId()).update();
        WebhookTestApp.Reply reply = app.get("/v1/endpoints", key);
        assertThat(reply.status()).isEqualTo(403);
        assertThat(reply.json().get("error").asString()).isEqualTo("tenant_suspended");
    }

    @Test
    void tenantKeysNeverReachTheOperatorApiAndTheOperatorKeyNeverReachesTenantRoutes() {
        String key = app.newTenant("auth-separation");
        assertThat(app.get("/admin/v1/tenants", key).status()).isEqualTo(401);
        assertThat(app.get("/admin/v1/tenants", "wrong-operator-key").status()).isEqualTo(401);
        assertThat(app.get("/admin/v1/tenants", WebhookTestApp.OPERATOR_KEY).status()).isEqualTo(200);
        assertThat(app.get("/v1/endpoints", WebhookTestApp.OPERATOR_KEY).status()).isEqualTo(401);
    }

    @Test
    void healthNeedsNoKey() {
        assertThat(app.management("/actuator/health").status()).isEqualTo(200);
    }

    @Test
    void theApiKeyIsShownOnceAndOnlyItsHashIsStored() {
        String key = app.newTenant("auth-stored");
        ApiKeys.Presented parsed = ApiKeys.parse(key).orElseThrow();
        byte[] stored = app.jdbc.sql("SELECT secret_hash FROM webhook.api_key WHERE key_id = :id")
                .param("id", parsed.keyId()).query(byte[].class).single();
        assertThat(stored).isEqualTo(ApiKeys.sha256(parsed.secret()));
        WebhookTestApp.Reply list = app.get("/admin/v1/tenants", WebhookTestApp.OPERATOR_KEY);
        assertThat(list.body()).doesNotContain(parsed.secret());
    }
}

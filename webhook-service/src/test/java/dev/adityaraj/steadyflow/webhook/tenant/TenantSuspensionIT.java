package dev.adityaraj.steadyflow.webhook.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.auth.ApiKeys;
import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** F-22: the operator suspends and reactivates tenants, and issues a key to a tenant that has none left. */
class TenantSuspensionIT {

    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        app = WebhookTestApp.get();
    }

    @Test
    void aSuspendedTenantGets403OnEveryRouteUntilReactivatedAndOtherTenantsAreUnaffected() {
        String suspended = app.newTenant("suspend-me");
        String other = app.newTenant("suspend-bystander");
        UUID id = tenantOf(suspended);

        WebhookTestApp.Reply reply = patch(id, "{\"status\":\"SUSPENDED\"}");
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
        assertThat(reply.json().get("status").asString()).isEqualTo("SUSPENDED");

        for (WebhookTestApp.Reply denied : new WebhookTestApp.Reply[] {
                app.get("/v1/endpoints", suspended),
                app.get("/v1/api-keys", suspended),
                app.postEvent(suspended, "suspended-1", "a.b", "{}")}) {
            assertThat(denied.status()).isEqualTo(403);
            assertThat(denied.json().get("error").asString()).isEqualTo("tenant_suspended");
        }
        assertThat(app.jdbc.sql("SELECT count(*) FROM webhook.event WHERE tenant_id = :id").param("id", id)
                .query(Long.class).single()).as("nothing was ingested").isZero();
        assertThat(app.get("/v1/endpoints", other).status()).isEqualTo(200);

        assertThat(patch(id, "{\"status\":\"SUSPENDED\"}").status()).as("suspending again is a no-op").isEqualTo(200);
        assertThat(patch(id, "{\"status\":\"ACTIVE\"}").json().get("status").asString()).isEqualTo("ACTIVE");
        assertThat(app.get("/v1/endpoints", suspended).status()).as("the same key works again").isEqualTo(200);
    }

    @Test
    void aRevokedKeyOfASuspendedTenantGets401NotA403() {
        // 403 would confirm to whoever holds a revoked key that it was once valid and whose it was.
        String key = app.newTenant("suspend-revoked");
        String keyId = ApiKeys.parse(key).orElseThrow().keyId();
        app.jdbc.sql("UPDATE webhook.api_key SET revoked_at = now() WHERE key_id = :id").param("id", keyId).update();
        patch(tenantOf(key), "{\"status\":\"SUSPENDED\"}");
        assertThat(app.get("/v1/endpoints", key).status()).isEqualTo(401);
    }

    @Test
    void theStatusMustBeActiveOrSuspendedAndTheTenantMustExist() {
        UUID id = tenantOf(app.newTenant("suspend-invalid"));
        assertThat(patch(id, "{\"status\":\"DELETED\"}").status()).isEqualTo(400);
        assertThat(patch(id, "{\"status\":\"suspended\"}").status()).as("case matters").isEqualTo(400);
        assertThat(patch(id, "{}").status()).isEqualTo(400);
        assertThat(patch(UUID.randomUUID(), "{\"status\":\"SUSPENDED\"}").status()).isEqualTo(404);
    }

    @Test
    void tenantKeysCannotSuspendTenants() {
        String key = app.newTenant("suspend-self");
        WebhookTestApp.Reply reply = app.send("PATCH", "/admin/v1/tenants/" + tenantOf(key), key, Map.of(),
                "{\"status\":\"SUSPENDED\"}");
        assertThat(reply.status()).isEqualTo(401);
    }

    @Test
    void theOperatorCanIssueAKeyToATenantThatHasNoWorkingKeyLeft() {
        String lost = app.newTenant("suspend-locked-out");
        UUID tenant = tenantOf(lost);
        app.jdbc.sql("UPDATE webhook.api_key SET revoked_at = now() WHERE tenant_id = :id").param("id", tenant).update();
        assertThat(app.get("/v1/endpoints", lost).status()).isEqualTo(401);

        WebhookTestApp.Reply issued = app.send("POST", "/admin/v1/tenants/" + tenant + "/api-keys",
                WebhookTestApp.OPERATOR_KEY, Map.of(), null);
        assertThat(issued.status()).as(issued.body()).isEqualTo(201);
        String fresh = issued.json().get("api_key").asString();
        assertThat(app.get("/v1/endpoints", fresh).status()).isEqualTo(200);
        assertThat(app.get("/v1/api-keys", fresh).json()).hasSize(2);

        assertThat(app.send("POST", "/admin/v1/tenants/" + UUID.randomUUID() + "/api-keys",
                WebhookTestApp.OPERATOR_KEY, Map.of(), null).status()).isEqualTo(404);
    }

    private static WebhookTestApp.Reply patch(UUID tenant, String body) {
        return app.send("PATCH", "/admin/v1/tenants/" + tenant, WebhookTestApp.OPERATOR_KEY, Map.of(), body);
    }

    private static UUID tenantOf(String key) {
        return app.jdbc.sql("SELECT tenant_id FROM webhook.api_key WHERE key_id = :id")
                .param("id", ApiKeys.parse(key).orElseThrow().keyId()).query(UUID.class).single();
    }
}

package dev.adityaraj.steadyflow.webhook.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Tenant names are unique ignoring case and surrounding spaces (ADR 0021). */
class OperatorApiIT {

    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        app = WebhookTestApp.get();
    }

    @Test
    void aSecondTenantWithTheSameNameIsRejectedAndCreatesNothing() {
        String name = "Acme " + UUID.randomUUID();
        WebhookTestApp.Reply first = create(name);
        assertThat(first.status()).isEqualTo(201);

        for (String variant : new String[] {name, name.toUpperCase(), "  " + name.toLowerCase() + "  "}) {
            WebhookTestApp.Reply again = create(variant);
            assertThat(again.status()).as("creating %s", variant).isEqualTo(409);
            assertThat(again.json().get("error").asString()).isEqualTo("conflict");
            assertThat(again.body()).doesNotContain("api_key");
        }

        // The rejected requests left no second tenant and no extra API key behind.
        assertThat(app.jdbc.sql("SELECT count(*) FROM webhook.tenant WHERE lower(name) = lower(:name)")
                .param("name", name).query(Long.class).single()).isEqualTo(1L);
        assertThat(app.jdbc.sql("""
                SELECT count(*) FROM webhook.api_key k JOIN webhook.tenant t ON t.id = k.tenant_id
                WHERE lower(t.name) = lower(:name)
                """).param("name", name).query(Long.class).single()).isEqualTo(1L);
    }

    @Test
    void namesAreStoredWithoutSurroundingSpaces() {
        String name = "Globex " + UUID.randomUUID();
        WebhookTestApp.Reply created = create("  " + name + "\t");
        assertThat(created.status()).isEqualTo(201);
        assertThat(created.json().get("tenant").get("name").asString()).isEqualTo(name);
    }

    @Test
    void aNameIsRequired() {
        assertThat(create("   ").status()).isEqualTo(400);
        assertThat(app.send("POST", "/admin/v1/tenants", WebhookTestApp.OPERATOR_KEY, Map.of(), "{}").status())
                .isEqualTo(400);
    }

    private static WebhookTestApp.Reply create(String name) {
        String body = "{\"name\":\"" + name.replace("\t", "\\t") + "\"}";
        return app.send("POST", "/admin/v1/tenants", WebhookTestApp.OPERATOR_KEY, Map.of(), body);
    }
}

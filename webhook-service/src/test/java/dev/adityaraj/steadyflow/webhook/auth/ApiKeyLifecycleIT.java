package dev.adityaraj.steadyflow.webhook.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** F-19, ADR 0008: a tenant creates, lists and revokes its own keys; keys can expire; last use is recorded. */
class ApiKeyLifecycleIT {

    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        app = WebhookTestApp.get();
    }

    @Test
    void aNewKeyWorksAtOnceAndItsSecretIsShownOnlyInTheCreateResponse() {
        String first = app.newTenant("keys-create");
        WebhookTestApp.Reply created = app.send("POST", "/v1/api-keys", first, Map.of(), null);
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        String second = created.json().get("api_key").asString();
        ApiKeys.Presented parsed = ApiKeys.parse(second).orElseThrow();
        assertThat(created.json().get("key_prefix").asString()).isEqualTo("sf_" + parsed.keyId());
        assertThat(created.json().get("expires_at").isNull()).isTrue();

        assertThat(app.get("/v1/endpoints", second).status()).isEqualTo(200);
        WebhookTestApp.Reply list = app.get("/v1/api-keys", second);
        assertThat(list.json().valueStream().map(k -> k.get("status").asString()).toList())
                .containsExactly("ACTIVE", "ACTIVE");
        assertThat(list.body()).doesNotContain(parsed.secret()).doesNotContain(ApiKeys.parse(first).orElseThrow().secret())
                .doesNotContain("api_key\"").doesNotContain("hash");
    }

    @Test
    void aRevokedKeyGets401FromTheNextRequestOnAndRevokingAgainChangesNothing() {
        String keep = app.newTenant("keys-revoke");
        String revoke = createKey(keep, null).get("api_key").asString();
        UUID id = idOf(keep, revoke);

        assertThat(app.send("DELETE", "/v1/api-keys/" + id, keep, Map.of(), null).status()).isEqualTo(204);
        assertThat(app.get("/v1/endpoints", revoke).status()).isEqualTo(401);
        assertThat(app.get("/v1/endpoints", keep).status()).as("the tenant's other key still works").isEqualTo(200);

        JsonNode listed = find(keep, id);
        assertThat(listed.get("status").asString()).isEqualTo("REVOKED");
        String revokedAt = listed.get("revoked_at").asString();
        assertThat(app.send("DELETE", "/v1/api-keys/" + id, keep, Map.of(), null).status())
                .as("a retried revoke succeeds").isEqualTo(204);
        assertThat(find(keep, id).get("revoked_at").asString()).as("and keeps the first time").isEqualTo(revokedAt);
    }

    @Test
    void aKeyCanRevokeItselfEvenWhenItIsTheLastOne() {
        // A leaked key must always be stoppable. The operator can issue a new one (OperatorApiIT).
        String only = app.newTenant("keys-self");
        assertThat(app.send("DELETE", "/v1/api-keys/" + idOf(only, only), only, Map.of(), null).status()).isEqualTo(204);
        assertThat(app.get("/v1/endpoints", only).status()).isEqualTo(401);
    }

    @Test
    void anotherTenantsKeyIsNotFoundAndKeepsWorking() {
        String mine = app.newTenant("keys-mine");
        String theirs = app.newTenant("keys-theirs");
        UUID theirId = idOf(theirs, theirs);

        WebhookTestApp.Reply reply = app.send("DELETE", "/v1/api-keys/" + theirId, mine, Map.of(), null);
        assertThat(reply.status()).isEqualTo(404);
        assertThat(app.get("/v1/endpoints", theirs).status()).isEqualTo(200);
        assertThat(app.get("/v1/api-keys", mine).json()).as("only the caller's own keys are listed").hasSize(1);
        assertThat(app.send("DELETE", "/v1/api-keys/" + UUID.randomUUID(), mine, Map.of(), null).status()).isEqualTo(404);
    }

    @Test
    void aKeyWithAnExpiryWorksUntilThenAndGets401After() {
        String key = app.newTenant("keys-expiry");
        Instant expiresAt = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        JsonNode created = createKey(key, "{\"expires_at\":\"" + expiresAt + "\"}");
        String expiring = created.get("api_key").asString();
        assertThat(Instant.parse(created.get("expires_at").asString())).isEqualTo(expiresAt);
        assertThat(app.get("/v1/endpoints", expiring).status()).isEqualTo(200);

        // Waiting an hour isn't practical; move the expiry into the past, as the clock would.
        UUID id = idOf(key, expiring);
        app.jdbc.sql("UPDATE webhook.api_key SET expires_at = now() - interval '1 second' WHERE id = :id")
                .param("id", id).update();
        assertThat(app.get("/v1/endpoints", expiring).status()).isEqualTo(401);
        assertThat(find(key, id).get("status").asString()).isEqualTo("EXPIRED");
    }

    @Test
    void anExpiryThatIsNotInTheFutureIsRejectedAndCreatesNothing() {
        String key = app.newTenant("keys-bad-expiry");
        for (String body : new String[] {
                "{\"expires_at\":\"" + Instant.now().minusSeconds(5) + "\"}",
                "{\"expires_at\":\"+10000-01-01T00:00:00Z\"}",
                "{\"expires_at\":\"tomorrow\"}"}) {
            WebhookTestApp.Reply reply = app.send("POST", "/v1/api-keys", key, Map.of(), body);
            assertThat(reply.status()).as(body + ": " + reply.body()).isEqualTo(400);
        }
        assertThat(app.get("/v1/api-keys", key).json()).hasSize(1);
    }

    @Test
    void lastUseIsRecordedAtMostOncePerInterval() {
        String key = app.newTenant("keys-last-used");
        UUID id = idOf(key, key);
        // newTenant's key has not been used yet, but idOf just used it.
        Instant firstUse = lastUsedAt(id);
        assertThat(firstUse).isNotNull();

        assertThat(app.get("/v1/endpoints", key).status()).isEqualTo(200);
        assertThat(lastUsedAt(id)).as("not written again within the interval").isEqualTo(firstUse);

        app.jdbc.sql("UPDATE webhook.api_key SET last_used_at = now() - interval '2 minutes' WHERE id = :id")
                .param("id", id).update();
        Instant backdated = lastUsedAt(id);
        assertThat(app.get("/v1/endpoints", key).status()).isEqualTo(200);
        assertThat(lastUsedAt(id)).as("written again once the interval has passed").isAfter(backdated);
    }

    @Test
    void theWriteItselfIsSkippedWithinTheIntervalSoSeveralApiInstancesStillWriteAboutOnce() {
        // Two instances can both read "due" at once; the condition in the UPDATE makes the second a no-op.
        String key = app.newTenant("keys-touch");
        String keyId = ApiKeys.parse(key).orElseThrow().keyId();
        UUID id = app.jdbc.sql("SELECT id FROM webhook.api_key WHERE key_id = :id").param("id", keyId)
                .query(UUID.class).single();
        ApiKeyRepository repository = app.context.getBean(ApiKeyRepository.class);

        repository.touchLastUsed(keyId, Duration.ofMinutes(1));
        Instant first = lastUsedAt(id);
        assertThat(first).isNotNull();
        repository.touchLastUsed(keyId, Duration.ofMinutes(1));
        assertThat(lastUsedAt(id)).isEqualTo(first);
    }

    @Test
    void aFailedAuthenticationDoesNotRecordUse() {
        String key = app.newTenant("keys-unused");
        String keyId = ApiKeys.parse(key).orElseThrow().keyId();
        assertThat(app.get("/v1/endpoints", "sf_" + keyId + "_wrong-secret").status()).isEqualTo(401);
        UUID id = app.jdbc.sql("SELECT id FROM webhook.api_key WHERE key_id = :id").param("id", keyId)
                .query(UUID.class).single();
        assertThat(lastUsedAt(id)).isNull();
    }

    private static JsonNode createKey(String bearer, String body) {
        WebhookTestApp.Reply reply = app.send("POST", "/v1/api-keys", bearer, Map.of(), body);
        assertThat(reply.status()).as(reply.body()).isEqualTo(201);
        return reply.json();
    }

    /** The id of {@code key}, found by listing with {@code bearer}. */
    private static UUID idOf(String bearer, String key) {
        String prefix = "sf_" + ApiKeys.parse(key).orElseThrow().keyId();
        return app.get("/v1/api-keys", bearer).json().valueStream()
                .filter(k -> k.get("key_prefix").asString().equals(prefix))
                .map(k -> UUID.fromString(k.get("id").asString()))
                .findFirst().orElseThrow();
    }

    private static JsonNode find(String bearer, UUID id) {
        return app.get("/v1/api-keys", bearer).json().valueStream()
                .filter(k -> k.get("id").asString().equals(id.toString())).findFirst().orElseThrow();
    }

    private static Instant lastUsedAt(UUID id) {
        return app.jdbc.sql("SELECT last_used_at FROM webhook.api_key WHERE id = :id").param("id", id)
                .query((rs, n) -> {
                    OffsetDateTime value = rs.getObject(1, OffsetDateTime.class);
                    return Optional.ofNullable(value).map(OffsetDateTime::toInstant);
                }).single().orElse(null);
    }
}

package dev.adityaraj.steadyflow.webhook.auth;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.api.BadRequestException;
import dev.adityaraj.steadyflow.webhook.api.NotFoundException;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.stereotype.Service;

/**
 * A tenant's API keys (F-19, ADR 0008): create, list, revoke. Each operation is one SQL statement, so none
 * needs a transaction of its own; {@link #create} joins the caller's when there is one (a new tenant's first key).
 */
@Service
public class ApiKeyService {

    /** A new key. {@code apiKey} is the full key, returned once and never stored. */
    public record Created(ApiKeyRepository.KeyRow key, String apiKey) {
        @Override
        public String toString() {
            return "ApiKeyService.Created[key=" + key + ", apiKey=redacted]";
        }
    }

    private static final Log log = LogFactory.getLog(ApiKeyService.class);
    /** PostgreSQL stores later times, but JSON clients and drivers disagree on years past 9999. */
    private static final Instant LATEST_EXPIRY = Instant.parse("9999-12-31T23:59:59Z");

    private final ApiKeyRepository keys;

    public ApiKeyService(ApiKeyRepository keys) {
        this.keys = keys;
    }

    /** {@code expiresAt} may be null (never expires); otherwise it must be in the future by the database clock. */
    public Created create(UUID tenantId, Instant expiresAt) {
        if (expiresAt != null && expiresAt.isAfter(LATEST_EXPIRY)) {
            throw new BadRequestException("expires_at must be before the year 10000");
        }
        ApiKeys.Generated generated = ApiKeys.generate();
        ApiKeyRepository.KeyRow key = keys.insert(UUID.randomUUID(), tenantId, generated.keyId(),
                        generated.secretHash(), expiresAt)
                .orElseThrow(() -> new BadRequestException("expires_at must be in the future"));
        log.info("api key created: tenant=" + tenantId + " keyId=" + key.keyId()
                + (expiresAt == null ? "" : " expiresAt=" + expiresAt));
        return new Created(key, generated.fullKey());
    }

    public List<ApiKeyRepository.KeyRow> list(UUID tenantId) {
        return keys.list(tenantId);
    }

    /**
     * Revokes the key; requests with it get 401 from the next one on. Any of the tenant's keys may be revoked,
     * including the one making the request and the last active one, so a leaked key can always be stopped.
     * A tenant left with no working key gets a new one from the operator.
     */
    public void revoke(UUID tenantId, UUID id) {
        ApiKeyRepository.KeyRow key = keys.revoke(tenantId, id).orElseThrow(() -> new NotFoundException("api key " + id));
        log.info("api key revoked: tenant=" + tenantId + " keyId=" + key.keyId());
    }
}

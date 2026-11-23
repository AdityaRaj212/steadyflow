package dev.adityaraj.steadyflow.webhook.auth;

import java.security.MessageDigest;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/**
 * Decides who a request is (ADR 0008). Kept apart from the servlet filter so the rules can be tested
 * without HTTP. Keys are looked up on every request and not cached, so a revocation takes effect at once.
 * A successful key's {@code last_used_at} is written when it is due, at most once per configured interval.
 */
@Service
public class Authenticator {

    /** The outcome of checking one {@code Authorization} header. */
    public sealed interface Result {
        record Tenant(UUID tenantId) implements Result {
        }

        /** 401: no key, an unknown or wrong key, or a revoked or expired one. */
        record Unauthenticated() implements Result {
        }

        /** 403: a valid key whose tenant is suspended. */
        record Forbidden() implements Result {
        }
    }

    private static final String BEARER = "Bearer ";
    private static final Log log = LogFactory.getLog(Authenticator.class);

    private final ApiKeyRepository keys;
    private final Optional<byte[]> operatorKeyHash;
    private final Duration lastUsedInterval;

    public Authenticator(ApiKeyRepository keys, OperatorProperties operator, ApiKeyProperties settings) {
        this.keys = keys;
        this.operatorKeyHash = operator.hashBytes();
        this.lastUsedInterval = settings.lastUsedInterval();
    }

    public boolean operatorConfigured() {
        return operatorKeyHash.isPresent();
    }

    public Result authenticateTenant(String authorization) {
        Optional<ApiKeys.Presented> presented = bearer(authorization).flatMap(ApiKeys::parse);
        if (presented.isEmpty()) {
            return new Result.Unauthenticated();
        }
        String keyId = presented.get().keyId();
        Optional<ApiKeyRepository.KeyForAuth> stored = keys.findForAuth(keyId, lastUsedInterval);
        // The secret is checked before anything else, so a caller without the secret learns nothing
        // about the key's state or its tenant's.
        if (stored.isEmpty() || !ApiKeys.matches(presented.get().secret(), stored.get().secretHash())) {
            return new Result.Unauthenticated();
        }
        ApiKeyRepository.KeyForAuth key = stored.get();
        if (key.revoked() || key.expired()) {
            return new Result.Unauthenticated();
        }
        if (!"ACTIVE".equals(key.tenantStatus())) {
            return new Result.Forbidden();
        }
        if (key.lastUsedDue()) {
            recordUse(keyId, key.tenantId());
        }
        return new Result.Tenant(key.tenantId());
    }

    /**
     * {@code last_used_at} is information for the tenant, not part of the access decision. If it can't be
     * written, the request still goes ahead and the next one after the interval tries again.
     */
    private void recordUse(String keyId, UUID tenantId) {
        try {
            keys.touchLastUsed(keyId, lastUsedInterval);
        } catch (DataAccessException e) {
            log.warn("could not record API key use: tenant=" + tenantId + " keyId=" + keyId + ": " + e.getMessage());
        }
    }

    public boolean authenticateOperator(String authorization) {
        Optional<String> presented = bearer(authorization);
        if (presented.isEmpty() || operatorKeyHash.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(ApiKeys.sha256(presented.get()), operatorKeyHash.get());
    }

    private static Optional<String> bearer(String authorization) {
        if (authorization == null || !authorization.startsWith(BEARER)) {
            return Optional.empty();
        }
        String token = authorization.substring(BEARER.length()).strip();
        return token.isEmpty() ? Optional.empty() : Optional.of(token);
    }
}

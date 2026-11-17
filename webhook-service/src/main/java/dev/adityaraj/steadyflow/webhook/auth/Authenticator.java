package dev.adityaraj.steadyflow.webhook.auth;

import java.security.MessageDigest;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;

/**
 * Decides who a request is (ADR 0008). Kept apart from the servlet filter so the rules can be tested
 * without HTTP. Keys are looked up on every request and not cached, so a revocation takes effect at once.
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

    private final ApiKeyRepository keys;
    private final Optional<byte[]> operatorKeyHash;

    public Authenticator(ApiKeyRepository keys, OperatorProperties operator) {
        this.keys = keys;
        this.operatorKeyHash = operator.hashBytes();
    }

    public boolean operatorConfigured() {
        return operatorKeyHash.isPresent();
    }

    public Result authenticateTenant(String authorization) {
        Optional<ApiKeys.Presented> presented = bearer(authorization).flatMap(ApiKeys::parse);
        if (presented.isEmpty()) {
            return new Result.Unauthenticated();
        }
        Optional<ApiKeyRepository.KeyForAuth> stored = keys.findForAuth(presented.get().keyId());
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
        return new Result.Tenant(key.tenantId());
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

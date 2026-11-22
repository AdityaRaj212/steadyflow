package dev.adityaraj.steadyflow.webhook.ratelimit;

import java.util.UUID;

/**
 * Spends one token of a tenant's limit (ADR 0017). An interface because the store is meant to be replaceable
 * (token leasing or Redis, if measurements call for it) without touching callers, and so callers can be
 * tested with a fake.
 */
public interface TenantRateLimiter {

    sealed interface Decision {
        record Allowed() implements Decision {
        }

        /** Refused: the client should wait {@code retryAfterSeconds} before trying again. */
        record Limited(long retryAfterSeconds) implements Decision {
        }
    }

    Decision tryAcquire(UUID tenantId, LimitName limit);
}

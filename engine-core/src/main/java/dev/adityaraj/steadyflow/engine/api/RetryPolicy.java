package dev.adityaraj.steadyflow.engine.api;

import java.time.Duration;

/**
 * Per-step retry settings (ADR 0005): capped exponential backoff with full jitter, see {@code Backoff}.
 *
 * @param base        the delay before the first retry
 * @param cap         the largest delay
 * @param maxAttempts the total number of attempts, including the first, counted since the last requeue
 */
public record RetryPolicy(Duration base, Duration cap, int maxAttempts) {

    public RetryPolicy {
        if (base.isNegative() || base.isZero()) {
            throw new IllegalArgumentException("base must be positive, was " + base);
        }
        if (cap.compareTo(base) < 0) {
            throw new IllegalArgumentException("cap " + cap + " must not be less than base " + base);
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be at least 1, was " + maxAttempts);
        }
    }
}

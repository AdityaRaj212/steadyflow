package dev.adityaraj.steadyflow.webhook.ratelimit;

import java.time.Duration;

/**
 * Token-bucket arithmetic (ADR 0017). A bucket holds up to {@code burst} tokens and gains {@code rate} per
 * second; each request spends one, and a bucket below one token refuses. Instead of a timer adding tokens,
 * the level is worked out lazily from the time since the last update. PostgresTenantRateLimiter does the same
 * sum in SQL, on the database clock.
 */
final class TokenBucket {

    private TokenBucket() {
    }

    /** The level after {@code elapsed}, capped at the burst. A clock that stepped backwards adds nothing. */
    static double refill(double tokens, Duration elapsed, Limit limit) {
        double seconds = Math.max(0, elapsed.toNanos() / 1e9);
        return Math.min(limit.burst(), tokens + limit.rate() * seconds);
    }

    /**
     * Seconds until a bucket at {@code level} holds one token again, rounded up to whole seconds as
     * {@code Retry-After} requires, and at least 1 so a client never retries in a tight loop.
     */
    static long secondsUntilToken(double level, double rate) {
        double seconds = (1 - level) / rate;
        // Subtract a hair before rounding up, so floating-point noise (5.0000000001) doesn't add a second.
        return Math.max(1, (long) Math.ceil(seconds - 1e-9));
    }
}

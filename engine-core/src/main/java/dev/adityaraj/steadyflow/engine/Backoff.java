package dev.adityaraj.steadyflow.engine;

import java.time.Duration;
import java.util.random.RandomGenerator;

import dev.adityaraj.steadyflow.engine.api.RetryPolicy;

/**
 * Capped exponential backoff with full jitter (ADR 0005, design.md D3). After attempt {@code n} fails,
 * the next one waits a random time between 0 and {@code min(cap, base × 2^(n-1))}: the first retry waits
 * up to {@code base}, and each later one up to twice as long, until the cap.
 *
 * <p>The random source is injected so tests can seed it. Production uses {@link java.util.Random},
 * which is safe to share between threads.
 */
public final class Backoff {

    private final RandomGenerator random;

    public Backoff(RandomGenerator random) {
        this.random = random;
    }

    /** How long to wait after {@code failedAttempt} (counted from 1) before trying again. */
    public Duration delayAfter(RetryPolicy policy, int failedAttempt) {
        long ceilingNanos = ceiling(policy, failedAttempt).toNanos();
        return Duration.ofNanos(random.nextLong(ceilingNanos + 1));
    }

    /** The upper bound of the delay after {@code failedAttempt}: {@code min(cap, base × 2^(failedAttempt-1))}. */
    static Duration ceiling(RetryPolicy policy, int failedAttempt) {
        if (failedAttempt < 1) {
            throw new IllegalArgumentException("failedAttempt counts from 1, was " + failedAttempt);
        }
        // Double step by step and stop at the cap, so a large attempt number can't overflow a shift.
        Duration ceiling = policy.base();
        for (int i = 1; i < failedAttempt && ceiling.compareTo(policy.cap()) < 0; i++) {
            ceiling = ceiling.multipliedBy(2);
        }
        return ceiling.compareTo(policy.cap()) < 0 ? ceiling : policy.cap();
    }
}

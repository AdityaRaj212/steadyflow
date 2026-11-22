package dev.adityaraj.steadyflow.webhook.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalLong;

/**
 * Throttles failed authentication per client address, in memory (ADR 0017). Checked before any key is looked
 * up, so a guessing client is slowed down and can't drive database reads. Not in PostgreSQL on purpose: the
 * keys are addresses an attacker chooses, and storing them would let the attacker drive database writes.
 *
 * <p>Each API instance keeps its own map, so with K instances an address gets up to K times the burst: an
 * approximate throttle, which is enough to slow guessing. The map is bounded: past {@code maxAddresses} it
 * forgets the least recently used address, so memory can't grow without limit, at the price that an attacker
 * cycling through many addresses can push others out.
 */
public class FailedAuthThrottle {

    private static final class Bucket {
        double tokens;
        Instant updatedAt;

        Bucket(double tokens, Instant updatedAt) {
            this.tokens = tokens;
            this.updatedAt = updatedAt;
        }
    }

    private final Limit limit;
    private final Clock clock;
    private final Map<String, Bucket> buckets;

    public FailedAuthThrottle(Limit limit, int maxAddresses, Clock clock) {
        this.limit = limit;
        this.clock = clock;
        // Access order, so the eldest entry is the least recently used one.
        this.buckets = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Bucket> eldest) {
                return size() > maxAddresses;
            }
        };
    }

    /** Empty if this address may try to authenticate, otherwise the seconds it should wait. Stores nothing new. */
    public synchronized OptionalLong retryAfterIfBlocked(String address) {
        Bucket bucket = buckets.get(address);
        if (bucket == null) {
            return OptionalLong.empty();
        }
        double level = refill(bucket);
        if (level >= limit.burst()) {
            buckets.remove(address);  // full again, the same as never having failed
            return OptionalLong.empty();
        }
        return level >= 1 ? OptionalLong.empty() : OptionalLong.of(TokenBucket.secondsUntilToken(level, limit.rate()));
    }

    /** Spends a token for a failed attempt. Returns true if the address is now blocked. */
    public synchronized boolean recordFailure(String address) {
        Bucket bucket = buckets.computeIfAbsent(address, a -> new Bucket(limit.burst(), clock.instant()));
        // Several requests can pass the check before any records its failure; never go below empty.
        bucket.tokens = Math.max(0, refill(bucket) - 1);
        return bucket.tokens < 1;
    }

    /** For tests: how many addresses are remembered. */
    synchronized int trackedAddresses() {
        return buckets.size();
    }

    private double refill(Bucket bucket) {
        Instant now = clock.instant();
        bucket.tokens = TokenBucket.refill(bucket.tokens, Duration.between(bucket.updatedAt, now), limit);
        bucket.updatedAt = now;
        return bucket.tokens;
    }
}

package dev.adityaraj.steadyflow.webhook.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.OptionalLong;

import org.junit.jupiter.api.Test;

/**
 * ADR 0017: failed authentication is throttled per client address, in memory, before any key is looked up.
 * Runs on a fake clock, so refill is exact and instant.
 */
class FailedAuthThrottleTest {

    /** A clock the test moves by hand. */
    static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-11-21T10:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    private final MutableClock clock = new MutableClock();
    // One failure back every 10 s, up to 3 in a row.
    private final FailedAuthThrottle throttle = new FailedAuthThrottle(new Limit(0.1, 3), 100, clock);

    @Test
    void anAddressIsBlockedAfterBurstFailures() {
        for (int i = 0; i < 3; i++) {
            assertThat(throttle.retryAfterIfBlocked("203.0.113.1")).as("failure " + i).isEmpty();
            throttle.recordFailure("203.0.113.1");
        }

        assertThat(throttle.retryAfterIfBlocked("203.0.113.1")).isEqualTo(OptionalLong.of(10));
    }

    @Test
    void anAddressWithNoFailuresIsNeverBlocked() {
        assertThat(throttle.retryAfterIfBlocked("203.0.113.2")).isEmpty();
        assertThat(throttle.trackedAddresses()).as("a check alone stores nothing").isZero();
    }

    @Test
    void retryAfterShrinksAsTheBucketRefills() {
        fail("203.0.113.3", 3);
        clock.advance(Duration.ofSeconds(4));

        assertThat(throttle.retryAfterIfBlocked("203.0.113.3")).isEqualTo(OptionalLong.of(6));
    }

    @Test
    void oneFailureIsAllowedAgainPerRefillPeriod() {
        fail("203.0.113.4", 3);
        clock.advance(Duration.ofSeconds(10));

        assertThat(throttle.retryAfterIfBlocked("203.0.113.4")).isEmpty();
        throttle.recordFailure("203.0.113.4");
        assertThat(throttle.retryAfterIfBlocked("203.0.113.4")).isPresent();
    }

    @Test
    void addressesAreThrottledIndependently() {
        fail("203.0.113.5", 3);

        assertThat(throttle.retryAfterIfBlocked("203.0.113.5")).isPresent();
        assertThat(throttle.retryAfterIfBlocked("203.0.113.6")).isEmpty();
    }

    @Test
    void failuresRacingPastTheCheckNeverDriveTheBucketBelowEmpty() {
        // Several requests can pass the check before any of them records its failure.
        fail("203.0.113.7", 10);
        clock.advance(Duration.ofSeconds(10));

        assertThat(throttle.retryAfterIfBlocked("203.0.113.7")).as("one token back, not -6").isEmpty();
    }

    @Test
    void theMapIsBoundedAndForgetsTheLeastRecentlyUsedAddress() {
        FailedAuthThrottle small = new FailedAuthThrottle(new Limit(0.1, 1), 2, clock);
        small.recordFailure("198.51.100.1");
        small.recordFailure("198.51.100.2");
        small.retryAfterIfBlocked("198.51.100.1");  // used again, so .2 is now the oldest
        small.recordFailure("198.51.100.3");

        assertThat(small.trackedAddresses()).isEqualTo(2);
        assertThat(small.retryAfterIfBlocked("198.51.100.1")).isPresent();
        assertThat(small.retryAfterIfBlocked("198.51.100.2")).as("forgotten").isEmpty();
        assertThat(small.retryAfterIfBlocked("198.51.100.3")).isPresent();
    }

    private void fail(String address, int times) {
        for (int i = 0; i < times; i++) {
            throttle.recordFailure(address);
        }
    }
}

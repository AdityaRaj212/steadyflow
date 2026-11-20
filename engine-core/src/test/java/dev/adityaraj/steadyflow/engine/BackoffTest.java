package dev.adityaraj.steadyflow.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import dev.adityaraj.steadyflow.engine.api.RetryPolicy;
import org.junit.jupiter.api.Test;

/** Capped exponential backoff with full jitter (ADR 0005), checked with a seeded random source. */
class BackoffTest {

    private static final RetryPolicy POLICY = new RetryPolicy(Duration.ofMillis(100), Duration.ofSeconds(2), 50);

    @Test
    void theCeilingDoublesFromBaseAndStopsAtTheCap() {
        assertThat(Backoff.ceiling(POLICY, 1)).isEqualTo(Duration.ofMillis(100));
        assertThat(Backoff.ceiling(POLICY, 2)).isEqualTo(Duration.ofMillis(200));
        assertThat(Backoff.ceiling(POLICY, 3)).isEqualTo(Duration.ofMillis(400));
        assertThat(Backoff.ceiling(POLICY, 5)).isEqualTo(Duration.ofMillis(1600));
        assertThat(Backoff.ceiling(POLICY, 6)).isEqualTo(Duration.ofSeconds(2));
        assertThat(Backoff.ceiling(POLICY, 7)).isEqualTo(Duration.ofSeconds(2));
    }

    @Test
    void largeAttemptNumbersDoNotOverflow() {
        RetryPolicy huge = new RetryPolicy(Duration.ofDays(1), Duration.ofDays(365), Integer.MAX_VALUE);
        assertThat(Backoff.ceiling(huge, 64)).isEqualTo(Duration.ofDays(365));
        assertThat(Backoff.ceiling(huge, Integer.MAX_VALUE)).isEqualTo(Duration.ofDays(365));
    }

    @Test
    void everyDelayLiesBetweenZeroAndTheCeiling() {
        Backoff backoff = new Backoff(new Random(42));
        for (int attempt = 1; attempt <= 10; attempt++) {
            Duration ceiling = Backoff.ceiling(POLICY, attempt);
            for (int i = 0; i < 1_000; i++) {
                assertThat(backoff.delayAfter(POLICY, attempt)).isBetween(Duration.ZERO, ceiling);
            }
        }
    }

    @Test
    void delaysSpreadAcrossTheWholeRange() {
        // Full jitter: the point is that retries which failed together don't fire together.
        Backoff backoff = new Backoff(new Random(7));
        Duration ceiling = Backoff.ceiling(POLICY, 4);
        List<Duration> delays = new ArrayList<>();
        for (int i = 0; i < 1_000; i++) {
            delays.add(backoff.delayAfter(POLICY, 4));
        }
        assertThat(delays).anyMatch(d -> d.compareTo(ceiling.dividedBy(10)) < 0);
        assertThat(delays).anyMatch(d -> d.compareTo(ceiling.multipliedBy(9).dividedBy(10)) > 0);
        assertThat(delays.stream().distinct().count()).isGreaterThan(900);
    }

    @Test
    void theSameSeedGivesTheSameSchedule() {
        Backoff a = new Backoff(new Random(1));
        Backoff b = new Backoff(new Random(1));
        for (int attempt = 1; attempt <= 8; attempt++) {
            assertThat(a.delayAfter(POLICY, attempt)).isEqualTo(b.delayAfter(POLICY, attempt));
        }
    }
}

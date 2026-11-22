package dev.adityaraj.steadyflow.webhook.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** ADR 0017: the token-bucket arithmetic. The PostgreSQL statement computes the same refill in SQL. */
class TokenBucketTest {

    private static final Limit TWO_PER_SECOND_BURST_10 = new Limit(2, 10);

    @Test
    void refillsInProportionToElapsedTime() {
        assertThat(TokenBucket.refill(3, Duration.ofMillis(1500), TWO_PER_SECOND_BURST_10)).isEqualTo(6.0);
    }

    @Test
    void neverRefillsPastTheBurst() {
        assertThat(TokenBucket.refill(9, Duration.ofSeconds(60), TWO_PER_SECOND_BURST_10)).isEqualTo(10.0);
    }

    @Test
    void noTimeMeansNoRefill() {
        assertThat(TokenBucket.refill(0.5, Duration.ZERO, TWO_PER_SECOND_BURST_10)).isEqualTo(0.5);
    }

    @Test
    void aClockThatStepsBackwardsRefillsNothing() {
        assertThat(TokenBucket.refill(4, Duration.ofSeconds(-5), TWO_PER_SECOND_BURST_10)).isEqualTo(4.0);
    }

    @ParameterizedTest(name = "level {0} at {1}/s: retry after {2}s")
    @CsvSource({
            "0,    2,    1",   // half a second, rounded up to the header's whole seconds
            "0,    0.2,  5",
            "0.5,  0.1,  5",
            "0.99, 0.01, 1",
            "0,    0.3,  4",   // 3.33 s rounds up, so a client that waits that long finds a token
            "0,    1000, 1",   // never 0: "retry after 0 seconds" invites a busy loop
    })
    void retryAfterIsTheTimeUntilOneTokenIsBackRoundedUp(double level, double rate, long seconds) {
        assertThat(TokenBucket.secondsUntilToken(level, rate)).isEqualTo(seconds);
    }

    @Test
    void aLimitNeedsAPositiveRateAndABurstOfAtLeastOne() {
        assertThatThrownBy(() -> new Limit(0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Limit(-1, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Limit(Double.NaN, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Limit(Double.POSITIVE_INFINITY, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Limit(1, 0)).isInstanceOf(IllegalArgumentException.class);
    }
}

package dev.adityaraj.steadyflow.webhook.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;

/** ADR 0024: a delivery is held back until at most {@code heldFrom + max-age}, then given up. */
class HoldLimitTest {

    private static final Instant HELD_FROM = Instant.parse("2026-11-21T10:00:00Z");
    private static final Duration MAX_AGE = Duration.ofHours(24);
    private static final Instant DEADLINE = HELD_FROM.plus(MAX_AGE);

    @Test
    void aYoungDeliveryIsDeferredToTheTimeAskedFor() {
        Instant now = HELD_FROM.plusSeconds(60);
        Instant wanted = now.plusSeconds(30);

        assertThat(HoldLimit.decide(HELD_FROM, now, MAX_AGE, wanted)).isEqualTo(new HoldLimit.DeferUntil(wanted));
    }

    @Test
    void aDeferralIsNeverScheduledPastTheDeadline() {
        Instant now = DEADLINE.minusSeconds(5);

        assertThat(HoldLimit.decide(HELD_FROM, now, MAX_AGE, now.plus(Duration.ofMinutes(10))))
                .isEqualTo(new HoldLimit.DeferUntil(DEADLINE));
    }

    @Test
    void aDeferralEndingExactlyAtTheDeadlineIsKept() {
        Instant now = DEADLINE.minusSeconds(5);

        assertThat(HoldLimit.decide(HELD_FROM, now, MAX_AGE, DEADLINE)).isEqualTo(new HoldLimit.DeferUntil(DEADLINE));
    }

    @Test
    void atTheDeadlineTheDeliveryIsGivenUp() {
        assertThat(HoldLimit.decide(HELD_FROM, DEADLINE, MAX_AGE, DEADLINE.plusSeconds(1)))
                .isEqualTo(new HoldLimit.Expired());
    }

    @Test
    void pastTheDeadlineTheDeliveryIsGivenUp() {
        assertThat(HoldLimit.decide(HELD_FROM, DEADLINE.plusSeconds(3600), MAX_AGE, DEADLINE.plusSeconds(3601)))
                .isEqualTo(new HoldLimit.Expired());
    }

    @Test
    void justBeforeTheDeadlineItIsStillDeferred() {
        Instant now = DEADLINE.minusMillis(1);

        assertThat(HoldLimit.decide(HELD_FROM, now, MAX_AGE, now.plusSeconds(1)))
                .isEqualTo(new HoldLimit.DeferUntil(DEADLINE));
    }
}

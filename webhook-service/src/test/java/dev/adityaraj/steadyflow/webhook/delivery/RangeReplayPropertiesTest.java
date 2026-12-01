package dev.adityaraj.steadyflow.webhook.delivery;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;

class RangeReplayPropertiesTest {

    @Test
    void aBatchMustHoldAtLeastOneDelivery() {
        assertThatThrownBy(() -> new RangeReplayProperties(0, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("batch-size");
    }

    @Test
    void thePauseMustNotBeNegative() {
        assertThatThrownBy(() -> new RangeReplayProperties(100, Duration.ofMillis(-1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("batch-pause");
    }

    @Test
    void noPauseIsAllowed() {
        assertThatCode(() -> new RangeReplayProperties(1, Duration.ZERO)).doesNotThrowAnyException();
    }
}

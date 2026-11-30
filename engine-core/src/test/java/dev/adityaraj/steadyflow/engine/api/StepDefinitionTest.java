package dev.adityaraj.steadyflow.engine.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;

class StepDefinitionTest {

    private static final RetryPolicy RETRY = new RetryPolicy(Duration.ofSeconds(1), Duration.ofSeconds(10), 3);
    private static final StepHandler HANDLER = context -> StepResult.completed(null);

    @Test
    void aStepWithoutADelayRunsAsSoonAsItIsScheduled() {
        StepDefinition step = new StepDefinition("a", HANDLER, RETRY, Duration.ofSeconds(5));
        assertThat(step.delay()).isZero();
    }

    @Test
    void withDelayReturnsACopyWithOnlyTheDelayChanged() {
        StepDefinition step = new StepDefinition("a", HANDLER, RETRY, Duration.ofSeconds(5));
        StepDefinition delayed = step.withDelay(Duration.ofHours(1));

        assertThat(delayed.delay()).isEqualTo(Duration.ofHours(1));
        assertThat(delayed.name()).isEqualTo("a");
        assertThat(delayed.handler()).isSameAs(HANDLER);
        assertThat(delayed.retryPolicy()).isEqualTo(RETRY);
        assertThat(delayed.executionTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(step.delay()).isZero();
    }

    @Test
    void rejectsANegativeDelay() {
        assertThatThrownBy(() -> new StepDefinition("a", HANDLER, RETRY, Duration.ofSeconds(5), Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("delay must not be negative");
    }

    @Test
    void rejectsAMissingDelay() {
        assertThatThrownBy(() -> new StepDefinition("a", HANDLER, RETRY, Duration.ofSeconds(5), null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("delay");
    }
}

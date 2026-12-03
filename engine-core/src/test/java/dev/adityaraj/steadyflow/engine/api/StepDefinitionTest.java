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

    // Sagas (F-15, ADR 0032).

    private static final CompensationHandler UNDO = context -> StepResult.completed(null);
    private static final RetryPolicy UNDO_RETRY = new RetryPolicy(Duration.ofSeconds(2), Duration.ofMinutes(1), 10);

    @Test
    void aStepHasNoCompensationUnlessOneIsGiven() {
        assertThat(new StepDefinition("a", HANDLER, RETRY, Duration.ofSeconds(5)).compensation()).isEmpty();
    }

    @Test
    void withCompensationReturnsACopyWithItsOwnRetryPolicyAndTimeout() {
        StepDefinition step = new StepDefinition("a", HANDLER, RETRY, Duration.ofSeconds(5)).withDelay(Duration.ofMinutes(1));
        StepDefinition undoable = step.withCompensation(UNDO, UNDO_RETRY, Duration.ofSeconds(20));

        assertThat(undoable.compensation()).hasValueSatisfying(c -> {
            assertThat(c.handler()).isSameAs(UNDO);
            assertThat(c.retryPolicy()).isEqualTo(UNDO_RETRY);
            assertThat(c.executionTimeout()).isEqualTo(Duration.ofSeconds(20));
        });
        assertThat(undoable.delay()).as("the rest of the step is unchanged").isEqualTo(Duration.ofMinutes(1));
        assertThat(undoable.retryPolicy()).isEqualTo(RETRY);
        assertThat(step.compensation()).isEmpty();
    }

    @Test
    void withDelayKeepsTheCompensation() {
        StepDefinition step = new StepDefinition("a", HANDLER, RETRY, Duration.ofSeconds(5))
                .withCompensation(UNDO, UNDO_RETRY, Duration.ofSeconds(20));

        assertThat(step.withDelay(Duration.ofHours(1)).compensation()).isEqualTo(step.compensation());
    }

    @Test
    void aCompensationNeedsAHandlerRetryPolicyAndPositiveTimeout() {
        assertThatThrownBy(() -> new Compensation(null, UNDO_RETRY, Duration.ofSeconds(1)))
                .isInstanceOf(NullPointerException.class).hasMessageContaining("handler");
        assertThatThrownBy(() -> new Compensation(UNDO, null, Duration.ofSeconds(1)))
                .isInstanceOf(NullPointerException.class).hasMessageContaining("retryPolicy");
        assertThatThrownBy(() -> new Compensation(UNDO, UNDO_RETRY, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("executionTimeout must be positive");
    }
}

package dev.adityaraj.steadyflow.engine.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class CompensationContextTest {

    private static final UUID ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Test
    void seesTheCompensatedStepsOwnOutputAndTheOnesBeforeIt() {
        CompensationContext context = new CompensationContext(ID, "trip", 1, 1, "{}",
                List.of(Optional.of("{\"flight\":\"F1\"}"), Optional.of("{\"hotel\":\"H1\"}")));

        assertThat(context.stepOutput()).contains("{\"hotel\":\"H1\"}");
        assertThat(context.output(0)).contains("{\"flight\":\"F1\"}");
    }

    @Test
    void itsIdempotencyKeyDiffersFromTheStepsSoARepeatFilterDoesNotDropTheUndo() {
        CompensationContext context = new CompensationContext(ID, "trip", 1, 1, "{}",
                List.of(Optional.empty(), Optional.empty()));
        StepContext step = new StepContext(ID, "trip", 1, 1, "{}", List.of(Optional.empty()));

        assertThat(context.idempotencyKey()).isEqualTo(ID + ":1:compensate").isNotEqualTo(step.idempotencyKey());
    }
}

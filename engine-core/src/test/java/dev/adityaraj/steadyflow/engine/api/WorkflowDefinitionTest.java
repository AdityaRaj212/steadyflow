package dev.adityaraj.steadyflow.engine.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

class WorkflowDefinitionTest {

    private static final RetryPolicy RETRY = new RetryPolicy(Duration.ofSeconds(1), Duration.ofSeconds(10), 3);

    private static StepDefinition step(String name) {
        return new StepDefinition(name, context -> StepResult.completed(null), RETRY, Duration.ofSeconds(5));
    }

    @Test
    void rejectsAWorkflowWithoutSteps() {
        assertThatThrownBy(() -> new WorkflowDefinition("empty", List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least one step");
    }

    @Test
    void rejectsDuplicateStepNames() {
        assertThatThrownBy(() -> new WorkflowDefinition("dup", List.of(step("a"), step("a"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("two steps named 'a'");
    }

    @Test
    void knowsItsLastStep() {
        WorkflowDefinition definition = new WorkflowDefinition("w", List.of(step("a"), step("b")));
        assertThat(definition.isLastStep(0)).isFalse();
        assertThat(definition.isLastStep(1)).isTrue();
    }

    @Test
    void findsTheNearestEarlierStepWithACompensation() {
        StepDefinition undoable = step("b").withCompensation(c -> StepResult.completed(null), RETRY, Duration.ofSeconds(5));
        WorkflowDefinition definition = new WorkflowDefinition("w", List.of(
                step("a").withCompensation(c -> StepResult.completed(null), RETRY, Duration.ofSeconds(5)),
                undoable, step("c"), step("d")));

        assertThat(definition.lastCompensableBefore(3)).as("c has none, so b").hasValue(1);
        assertThat(definition.lastCompensableBefore(1)).hasValue(0);
        assertThat(definition.lastCompensableBefore(0)).as("nothing before the first step").isEmpty();
        assertThat(new WorkflowDefinition("plain", List.of(step("a"), step("b"))).lastCompensableBefore(1)).isEmpty();
    }

    @Test
    void registryRejectsATypeRegisteredTwice() {
        WorkflowDefinition w = new WorkflowDefinition("w", List.of(step("a")));
        assertThatThrownBy(() -> new WorkflowRegistry(List.of(w, w)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("registered twice");
    }

    @Test
    void registryFailsClearlyForAnUnknownType() {
        WorkflowRegistry registry = new WorkflowRegistry(List.of());
        assertThatThrownBy(() -> registry.get("nope"))
                .isInstanceOf(WorkflowRegistry.UnknownWorkflowException.class)
                .hasMessageContaining("nope");
    }

    @Test
    void retryPolicyRejectsBadValues() {
        assertThatThrownBy(() -> new RetryPolicy(Duration.ZERO, Duration.ofSeconds(1), 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryPolicy(Duration.ofSeconds(2), Duration.ofSeconds(1), 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryPolicy(Duration.ofSeconds(1), Duration.ofSeconds(1), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

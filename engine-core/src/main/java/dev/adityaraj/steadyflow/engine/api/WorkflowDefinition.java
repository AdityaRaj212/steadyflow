package dev.adityaraj.steadyflow.engine.api;

import java.util.HashSet;
import java.util.List;
import java.util.OptionalInt;
import java.util.Set;

/**
 * A workflow type: a name plus an ordered list of steps, defined in Java code (F-20).
 *
 * @param type  unique name, used as {@code workflow_run.workflow_type}
 * @param steps at least one step, with unique names
 */
public record WorkflowDefinition(String type, List<StepDefinition> steps) {

    public WorkflowDefinition {
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("workflow type must not be blank");
        }
        steps = List.copyOf(steps);
        if (steps.isEmpty()) {
            throw new IllegalArgumentException("workflow '" + type + "' must have at least one step");
        }
        Set<String> names = new HashSet<>();
        for (StepDefinition step : steps) {
            if (!names.add(step.name())) {
                throw new IllegalArgumentException("workflow '" + type + "' has two steps named '" + step.name() + "'");
            }
        }
    }

    public StepDefinition step(int index) {
        return steps.get(index);
    }

    public boolean isLastStep(int index) {
        return index == steps.size() - 1;
    }

    /**
     * The nearest step before {@code index} that has a compensation, or empty if none does. Steps run one at a
     * time, so while step {@code index} runs or is being undone, every step before it has completed.
     */
    public OptionalInt lastCompensableBefore(int index) {
        for (int i = index - 1; i >= 0; i--) {
            if (steps.get(i).compensation().isPresent()) {
                return OptionalInt.of(i);
            }
        }
        return OptionalInt.empty();
    }
}

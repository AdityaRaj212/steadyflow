package dev.adityaraj.steadyflow.engine.api;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * What a compensation sees when it runs (ADR 0032).
 *
 * @param workflowId   the run this step belongs to
 * @param workflowType the registered workflow type name
 * @param stepIndex    the position of the step being undone, from 0
 * @param attempt      this claim's attempt number for the compensation, from 1, counted apart from the step's
 * @param input        the workflow input, as the JSON text given to {@code start}
 * @param outputs      outputs of steps 0 to {@code stepIndex} inclusive, as JSON text, in step order: unlike a
 *                     step, a compensation sees its own step's output, which is usually what it has to undo
 */
public record CompensationContext(
        UUID workflowId,
        String workflowType,
        int stepIndex,
        int attempt,
        String input,
        List<Optional<String>> outputs) {

    public CompensationContext {
        outputs = List.copyOf(outputs);
        if (outputs.size() != stepIndex + 1) {
            throw new IllegalArgumentException("expected outputs of steps 0 to " + stepIndex + ", got " + outputs.size());
        }
    }

    /** Output of the step being undone, such as the booking reference to cancel. */
    public Optional<String> stepOutput() {
        return outputs.get(stepIndex);
    }

    /** Output of this step or an earlier one. */
    public Optional<String> output(int stepIndex) {
        return outputs.get(stepIndex);
    }

    /**
     * A key that is the same every time this compensation runs. It differs from the step's own key, so a system
     * that drops repeats by key doesn't take the undo for a repeat of the step.
     */
    public String idempotencyKey() {
        return workflowId + ":" + stepIndex + ":compensate";
    }
}

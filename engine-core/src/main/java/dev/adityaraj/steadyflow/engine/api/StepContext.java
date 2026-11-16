package dev.adityaraj.steadyflow.engine.api;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * What a handler sees when it runs.
 *
 * @param workflowId      the run this step belongs to
 * @param workflowType    the registered workflow type name
 * @param stepIndex       this step's position, from 0
 * @param attempt         this claim's attempt number, from 1
 * @param input           the workflow input, as the JSON text given to {@code start}
 * @param previousOutputs outputs of steps 0 to stepIndex-1, as JSON text, in step order
 */
public record StepContext(
        UUID workflowId,
        String workflowType,
        int stepIndex,
        int attempt,
        String input,
        List<Optional<String>> previousOutputs) {

    public StepContext {
        previousOutputs = List.copyOf(previousOutputs);
    }

    /** Output of an earlier step, if it recorded one. */
    public Optional<String> output(int stepIndex) {
        return previousOutputs.get(stepIndex);
    }

    /**
     * A key that is the same every time this step runs, so a step that calls an external system can
     * pass it along and let that system drop repeats.
     */
    public String idempotencyKey() {
        return workflowId + ":" + stepIndex;
    }
}

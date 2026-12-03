package dev.adityaraj.steadyflow.engine.api;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** A read-only picture of one workflow run, its steps and their attempts (F-10 inspection). */
public record WorkflowView(
        UUID id,
        String workflowType,
        String idempotencyKey,
        String partitionKey,
        WorkflowStatus status,
        int currentStep,
        Instant createdAt,
        List<StepView> steps) {

    public record StepView(
            int stepIndex,
            StepStatus status,
            Optional<String> output,
            Optional<String> lastError,
            List<AttemptView> attempts) {
    }

    /** @param kind whether this attempt ran the step or its compensation (ADR 0032); each kind numbers its own */
    public record AttemptView(
            TaskKind kind,
            int attempt,
            String workerId,
            Optional<String> outcome,
            Optional<String> error,
            Instant startedAt,
            Optional<Instant> finishedAt) {
    }
}

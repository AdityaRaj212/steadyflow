package dev.adityaraj.steadyflow.engine.internal;

import java.util.UUID;

/**
 * A task this worker has leased. {@code leaseToken} is the fencing token: every later write about this
 * task must match it, or the lease was lost (ADR 0004).
 */
public record ClaimedTask(long id, UUID workflowId, int stepIndex, TaskKind kind, String partitionKey, int attempt,
                          long leaseToken) {
}

package dev.adityaraj.steadyflow.engine.internal;

import java.time.Duration;
import java.util.UUID;

import dev.adityaraj.steadyflow.engine.api.TaskKind;

/**
 * A task this worker has leased. {@code leaseToken} is the fencing token: every later write about this
 * task must match it, or the lease was lost (ADR 0004).
 *
 * @param attempt           this claim's attempt number for the step, counted from 1 and never reset
 * @param requeuedAtAttempt the attempt number when the step was last requeued, or 0
 * @param overdue           how long the task had been due when it was claimed, by the database clock
 * @param tookOverLease     true if an earlier claim's lease expired without being given back: that worker
 *                          crashed, stalled or could not record its result, and this claim recovers the task
 */
public record ClaimedTask(long id, UUID workflowId, int stepIndex, TaskKind kind, String partitionKey, int attempt,
                          long leaseToken, int requeuedAtAttempt, Duration overdue, boolean tookOverLease) {

    /** Attempts made since the last requeue, including this one. The retry limit applies to this number. */
    public int attemptsUsed() {
        return attempt - requeuedAtAttempt;
    }
}

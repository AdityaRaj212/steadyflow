package dev.adityaraj.steadyflow.engine.api;

/** Workflow states (design.md section 5.5). Stored as text in {@code workflow_run.status}. */
public enum WorkflowStatus {
    RUNNING,
    COMPLETED,
    DEAD_LETTERED,
    COMPENSATING,
    COMPENSATED;

    public boolean isTerminal() {
        return this == COMPLETED || this == COMPENSATED || this == DEAD_LETTERED;
    }
}

package dev.adityaraj.steadyflow.engine.api;

/** Step states. Stored as text in {@code step_run.status}. */
public enum StepStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED
}

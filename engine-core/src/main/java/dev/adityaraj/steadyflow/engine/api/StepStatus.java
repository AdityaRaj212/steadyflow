package dev.adityaraj.steadyflow.engine.api;

/** Step states. Stored as text in {@code step_run.status}. */
public enum StepStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED,
    /** Sagas (ADR 0032): the step completed, and its compensation is pending or running. */
    COMPENSATING,
    /** The step's compensation completed. */
    COMPENSATED,
    /**
     * The step's compensation failed permanently, so the run is dead-lettered with this step half undone. Requeue
     * resumes compensating here.
     */
    COMPENSATION_FAILED
}

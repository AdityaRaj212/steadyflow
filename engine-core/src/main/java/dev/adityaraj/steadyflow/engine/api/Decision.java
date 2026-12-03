package dev.adityaraj.steadyflow.engine.api;

/** What the engine decided after a step reported its result. Passed to {@link CompletionHook}s. */
public enum Decision {
    /** The step's output is saved and the next step is scheduled, or the workflow is complete. */
    COMPLETED,
    /** The step will run again later. */
    RETRY_SCHEDULED,
    /**
     * The step failed permanently and the workflow is dead-lettered. For a compensation: it failed permanently, and
     * the workflow is dead-lettered half undone (ADR 0032).
     */
    DEAD_LETTERED,
    /**
     * Sagas (ADR 0032): the step failed permanently, and the workflow started undoing its completed steps, newest
     * first. Without an earlier step to undo, the decision is {@link #DEAD_LETTERED} instead.
     */
    COMPENSATING,
    /**
     * A compensation completed. The next earlier one is scheduled, or the workflow is compensated. A compensation's
     * retry is {@link #RETRY_SCHEDULED}.
     */
    COMPENSATED,
    /**
     * The step asked to run later ({@link StepResult.Defer}); the attempt was not counted. Never passed to a
     * hook, because a Defer carries none.
     */
    DEFERRED
}

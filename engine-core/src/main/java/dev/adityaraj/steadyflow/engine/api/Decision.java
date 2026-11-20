package dev.adityaraj.steadyflow.engine.api;

/** What the engine decided after a step reported its result. Passed to {@link CompletionHook}s. */
public enum Decision {
    /** The step's output is saved and the next step is scheduled, or the workflow is complete. */
    COMPLETED,
    /** The step will run again later. */
    RETRY_SCHEDULED,
    /** The step failed permanently and the workflow is dead-lettered. */
    DEAD_LETTERED,
    /**
     * The step asked to run later ({@link StepResult.Defer}); the attempt was not counted. Never passed to a
     * hook, because a Defer carries none.
     */
    DEFERRED
}

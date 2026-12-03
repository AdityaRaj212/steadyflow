package dev.adityaraj.steadyflow.engine.api;

/**
 * The code that runs a step. It may run more than once for the same step (at-least-once execution),
 * so it must be safe to repeat; {@link StepContext#idempotencyKey()} is stable across repeats.
 *
 * <p>An exception thrown here is treated as {@link StepResult.Retry} with no hook, and if it ends the last
 * attempt the engine calls {@link #onAttemptsExhaustedWithoutResult}. So is running past the step's execution
 * timeout: the handler's thread is then interrupted, and only a result it returns within the interrupt grace is
 * recorded (see {@link #execute}).
 */
@FunctionalInterface
public interface StepHandler {

    /**
     * Runs one attempt. If the step's execution timeout fires, the engine interrupts this thread and waits up to
     * {@code EngineSettings.interruptGrace} for a result. One returned in that time is recorded with its hook;
     * a {@link StepResult.Retry} gets the timeout as its error (ADR 0023). Anything returned later is ignored.
     */
    StepResult execute(StepContext context) throws Exception;

    /**
     * Called when this step fails permanently without a result from the handler: the retry limit is used up and
     * the last attempt reported nothing. The engine then dead-letters the run, or starts compensating it (ADR 0032).
     * The last attempt reported nothing in one of three ways:
     * <ul>
     *   <li>every attempt's worker crashed or lost its lease (S-11);</li>
     *   <li>it timed out and the handler gave no result within the interrupt grace (ADR 0023);</li>
     *   <li>the handler threw (ADR 0033).</li>
     * </ul>
     * A handler's own hooks never run in those cases, so this is where a caller keeps its own tables in step.
     *
     * <p>Runs inside the engine's transaction, like a {@link CompletionHook}. Must not make network calls.
     */
    default void onAttemptsExhaustedWithoutResult(StepContext context) {
    }
}

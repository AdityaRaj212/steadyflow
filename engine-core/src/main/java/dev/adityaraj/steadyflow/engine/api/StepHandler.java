package dev.adityaraj.steadyflow.engine.api;

/**
 * The code that runs a step. It may run more than once for the same step (at-least-once execution),
 * so it must be safe to repeat; {@link StepContext#idempotencyKey()} is stable across repeats.
 *
 * <p>An exception thrown here is treated as {@link StepResult.Retry}. So is running past the step's
 * execution timeout: the handler's thread is then interrupted, and its eventual result is ignored.
 */
@FunctionalInterface
public interface StepHandler {

    StepResult execute(StepContext context) throws Exception;

    /**
     * Called when the engine dead-letters this step without a result from the handler: every attempt up to
     * the retry limit started, but none reported back, because its worker crashed or lost its lease (S-11).
     * A handler's own hooks never run in that case, so this is where a caller keeps its own tables in step.
     *
     * <p>Runs inside the engine's transaction, like a {@link CompletionHook}. Must not make network calls.
     */
    default void onAttemptsExhaustedWithoutResult(StepContext context) {
    }
}

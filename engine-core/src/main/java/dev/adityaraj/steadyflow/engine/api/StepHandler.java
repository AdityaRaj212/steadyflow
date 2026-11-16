package dev.adityaraj.steadyflow.engine.api;

/**
 * The code that runs a step. It may run more than once for the same step (at-least-once execution),
 * so it must be safe to repeat; {@link StepContext#idempotencyKey()} is stable across repeats.
 *
 * <p>An exception thrown here is treated as {@link StepResult.Retry}.
 */
@FunctionalInterface
public interface StepHandler {

    StepResult execute(StepContext context) throws Exception;
}

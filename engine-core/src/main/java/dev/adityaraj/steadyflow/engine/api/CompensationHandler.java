package dev.adityaraj.steadyflow.engine.api;

/**
 * The code that undoes a completed step when a later step fails permanently (F-15, ADR 0007 and ADR 0032).
 *
 * <p>It may run more than once (at-least-once execution), and the step it undoes may have been only partly done,
 * so it must be safe to repeat and must tolerate "nothing to undo". {@link CompensationContext#idempotencyKey()}
 * is stable across repeats and differs from the step's own key.
 *
 * <p>An exception thrown here is treated as {@link StepResult.Retry}, and so is running past the compensation's
 * execution timeout, as for a step. {@code Completed} moves on to the next earlier compensation (its output is
 * ignored); {@code Fail}, or running out of attempts, dead-letters the run for a human; {@code Defer} runs it later.
 */
@FunctionalInterface
public interface CompensationHandler {

    StepResult compensate(CompensationContext context) throws Exception;
}

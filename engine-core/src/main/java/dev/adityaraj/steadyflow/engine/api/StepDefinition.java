package dev.adityaraj.steadyflow.engine.api;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * One step of a workflow (F-20).
 *
 * @param name             unique within the workflow; used in logs and inspection
 * @param handler          the code to run
 * @param retryPolicy      how failures are retried
 * @param executionTimeout how long one attempt may run before it is interrupted and treated as a Retry
 * @param delay            how long after it is scheduled the step becomes due (F-11, ADR 0006): after the previous
 *                         step completes, or after the workflow starts for the first step. Zero means at once. It
 *                         applies only then: a retry waits for its backoff, a requeue runs at once, and the step's
 *                         compensation doesn't wait.
 * @param compensation     how to undo this step once it has completed, if a later step fails permanently (F-15,
 *                         ADR 0032); empty if it needs no undo
 */
public record StepDefinition(String name, StepHandler handler, RetryPolicy retryPolicy, Duration executionTimeout,
                             Duration delay, Optional<Compensation> compensation) {

    public StepDefinition {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("step name must not be blank");
        }
        Objects.requireNonNull(handler, "handler");
        Objects.requireNonNull(retryPolicy, "retryPolicy");
        if (executionTimeout.isNegative() || executionTimeout.isZero()) {
            throw new IllegalArgumentException("executionTimeout must be positive, was " + executionTimeout);
        }
        Objects.requireNonNull(delay, "delay");
        if (delay.isNegative()) {
            throw new IllegalArgumentException("delay must not be negative, was " + delay);
        }
        Objects.requireNonNull(compensation, "compensation");
    }

    /** A step with no compensation. */
    public StepDefinition(String name, StepHandler handler, RetryPolicy retryPolicy, Duration executionTimeout,
                          Duration delay) {
        this(name, handler, retryPolicy, executionTimeout, delay, Optional.empty());
    }

    /** A step that is due as soon as it is scheduled, with no compensation. */
    public StepDefinition(String name, StepHandler handler, RetryPolicy retryPolicy, Duration executionTimeout) {
        this(name, handler, retryPolicy, executionTimeout, Duration.ZERO);
    }

    /** This step, becoming due {@code delay} after it is scheduled. */
    public StepDefinition withDelay(Duration delay) {
        return new StepDefinition(name, handler, retryPolicy, executionTimeout, delay, compensation);
    }

    /** This step, undone by {@code handler} with its own retry policy and timeout if a later step fails. */
    public StepDefinition withCompensation(CompensationHandler handler, RetryPolicy retryPolicy, Duration executionTimeout) {
        return new StepDefinition(name, this.handler, this.retryPolicy, this.executionTimeout, delay,
                Optional.of(new Compensation(handler, retryPolicy, executionTimeout)));
    }
}

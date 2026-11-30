package dev.adityaraj.steadyflow.engine.api;

import java.time.Duration;
import java.util.Objects;

/**
 * One step of a workflow (F-20).
 *
 * @param name             unique within the workflow; used in logs and inspection
 * @param handler          the code to run
 * @param retryPolicy      how failures are retried
 * @param executionTimeout how long one attempt may run before it is interrupted and treated as a Retry
 * @param delay            how long after it is scheduled the step becomes due (F-11, ADR 0006): after the previous
 *                         step completes, or after the workflow starts for the first step. Zero means at once. It
 *                         applies only then: a retry waits for its backoff, and a requeue runs at once.
 */
public record StepDefinition(String name, StepHandler handler, RetryPolicy retryPolicy, Duration executionTimeout,
                             Duration delay) {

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
    }

    /** A step that is due as soon as it is scheduled. */
    public StepDefinition(String name, StepHandler handler, RetryPolicy retryPolicy, Duration executionTimeout) {
        this(name, handler, retryPolicy, executionTimeout, Duration.ZERO);
    }

    /** This step, becoming due {@code delay} after it is scheduled. */
    public StepDefinition withDelay(Duration delay) {
        return new StepDefinition(name, handler, retryPolicy, executionTimeout, delay);
    }
}

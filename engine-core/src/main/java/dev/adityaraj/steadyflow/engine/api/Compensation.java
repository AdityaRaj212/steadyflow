package dev.adityaraj.steadyflow.engine.api;

import java.time.Duration;
import java.util.Objects;

/**
 * How a step is undone (F-15, ADR 0032). It has its own retry policy and timeout, because an undo often has
 * different limits from the action it undoes.
 *
 * @param handler          the code that undoes the step
 * @param retryPolicy      how failures of the compensation are retried
 * @param executionTimeout how long one attempt may run before it is interrupted and treated as a Retry
 */
public record Compensation(CompensationHandler handler, RetryPolicy retryPolicy, Duration executionTimeout) {

    public Compensation {
        Objects.requireNonNull(handler, "handler");
        Objects.requireNonNull(retryPolicy, "retryPolicy");
        if (executionTimeout.isNegative() || executionTimeout.isZero()) {
            throw new IllegalArgumentException("executionTimeout must be positive, was " + executionTimeout);
        }
    }
}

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
 */
public record StepDefinition(String name, StepHandler handler, RetryPolicy retryPolicy, Duration executionTimeout) {

    public StepDefinition {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("step name must not be blank");
        }
        Objects.requireNonNull(handler, "handler");
        Objects.requireNonNull(retryPolicy, "retryPolicy");
        if (executionTimeout.isNegative() || executionTimeout.isZero()) {
            throw new IllegalArgumentException("executionTimeout must be positive, was " + executionTimeout);
        }
    }
}

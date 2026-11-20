package dev.adityaraj.steadyflow.engine.api;

import java.time.Duration;
import java.util.Objects;

/**
 * Engine-wide settings. The application binds these from configuration and passes them in; the engine
 * itself reads no configuration files.
 *
 * @param leaseDuration           how long a claim keeps a task away from other workers
 * @param defaultRetryPolicy      used by steps that don't set their own
 * @param defaultExecutionTimeout used by steps that don't set their own
 * @param interruptGrace          after a step's timeout interrupts its handler, how long to wait for the
 *                                handler's own result before recording a bare timeout (ADR 0023)
 */
public record EngineSettings(Duration leaseDuration, RetryPolicy defaultRetryPolicy, Duration defaultExecutionTimeout,
                             Duration interruptGrace) {

    public EngineSettings {
        if (leaseDuration.isNegative() || leaseDuration.isZero()) {
            throw new IllegalArgumentException("leaseDuration must be positive, was " + leaseDuration);
        }
        Objects.requireNonNull(defaultRetryPolicy, "defaultRetryPolicy");
        if (defaultExecutionTimeout.isNegative() || defaultExecutionTimeout.isZero()) {
            throw new IllegalArgumentException("defaultExecutionTimeout must be positive, was " + defaultExecutionTimeout);
        }
        if (interruptGrace.isNegative()) {
            throw new IllegalArgumentException("interruptGrace must not be negative, was " + interruptGrace);
        }
    }
}

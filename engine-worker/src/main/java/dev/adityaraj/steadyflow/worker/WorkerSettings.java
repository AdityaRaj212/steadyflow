package dev.adityaraj.steadyflow.worker;

import java.time.Duration;

/**
 * Worker runtime settings. Bound from configuration by the application.
 *
 * @param maxInFlight     how many steps one worker runs at once; the claim asks for at most the free slots
 * @param pollIntervalMin the pause after an empty claim, before polling again
 * @param pollIntervalMax the pause grows (doubling) up to this while the worker stays idle
 * @param shutdownGrace   how long {@link Worker#stop()} lets in-flight steps finish before returning them
 * @param releaseTimeout  how long {@link Worker#stop()} then waits for unfinished tasks to be returned
 */
public record WorkerSettings(int maxInFlight, Duration pollIntervalMin, Duration pollIntervalMax, Duration shutdownGrace,
                             Duration releaseTimeout) {

    public WorkerSettings {
        if (maxInFlight < 1) {
            throw new IllegalArgumentException("maxInFlight must be at least 1, was " + maxInFlight);
        }
        if (pollIntervalMin.isNegative() || pollIntervalMin.isZero()) {
            throw new IllegalArgumentException("pollIntervalMin must be positive, was " + pollIntervalMin);
        }
        if (pollIntervalMax.compareTo(pollIntervalMin) < 0) {
            throw new IllegalArgumentException("pollIntervalMax " + pollIntervalMax + " must not be less than pollIntervalMin " + pollIntervalMin);
        }
        if (shutdownGrace.isNegative()) {
            throw new IllegalArgumentException("shutdownGrace must not be negative, was " + shutdownGrace);
        }
        if (releaseTimeout.isNegative()) {
            throw new IllegalArgumentException("releaseTimeout must not be negative, was " + releaseTimeout);
        }
    }
}

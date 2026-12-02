package dev.adityaraj.steadyflow.webhook.circuit;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code steadyflow.circuit.*}: the per-endpoint circuit breaker (ADR 0012, design.md D10). The defaults are
 * starting points, to be tuned from measurements.
 *
 * @param failureThreshold consecutive counted failures that open the circuit
 * @param openBase         how long the circuit stays open the first time; it doubles on each failed probe
 * @param openCap          the longest the circuit stays open
 * @param probeLease       how long one worker's probe claim lasts before another worker may probe instead
 * @param deferJitter      while a probe is in flight, deliveries held back wait a random time up to this, so
 *                         they don't all come back at the same instant. Deliveries held by an OPEN circuit are
 *                         spread over the next open period instead (ADR 0030).
 */
@ConfigurationProperties("steadyflow.circuit")
public record CircuitProperties(
        @DefaultValue("5") int failureThreshold,
        @DefaultValue("30s") Duration openBase,
        @DefaultValue("10m") Duration openCap,
        @DefaultValue("30s") Duration probeLease,
        @DefaultValue("5s") Duration deferJitter) {

    public CircuitProperties {
        if (failureThreshold < 1) {
            throw new IllegalArgumentException("steadyflow.circuit.failure-threshold must be at least 1");
        }
        requirePositive(openBase, "open-base");
        requirePositive(probeLease, "probe-lease");
        if (openCap.compareTo(openBase) < 0) {
            throw new IllegalArgumentException("steadyflow.circuit.open-cap must not be shorter than open-base");
        }
        if (deferJitter.isNegative()) {
            throw new IllegalArgumentException("steadyflow.circuit.defer-jitter must not be negative");
        }
    }

    private static void requirePositive(Duration value, String name) {
        if (value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException("steadyflow.circuit." + name + " must be positive, was " + value);
        }
    }
}

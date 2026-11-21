package dev.adityaraj.steadyflow.webhook.circuit;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code steadyflow.bulkhead.*} (ADR 0012). The default is a starting point, to be tuned from measurements.
 *
 * @param perEndpoint in-flight requests allowed per endpoint per worker
 * @param defer       how long a delivery turned away by the bulkhead waits (plus up to as much again, at random)
 */
@ConfigurationProperties("steadyflow.bulkhead")
public record BulkheadProperties(
        @DefaultValue("8") int perEndpoint,
        @DefaultValue("1s") Duration defer) {

    public BulkheadProperties {
        if (perEndpoint < 1) {
            throw new IllegalArgumentException("steadyflow.bulkhead.per-endpoint must be at least 1");
        }
        if (defer.isNegative() || defer.isZero()) {
            throw new IllegalArgumentException("steadyflow.bulkhead.defer must be positive, was " + defer);
        }
    }
}

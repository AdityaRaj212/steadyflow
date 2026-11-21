package dev.adityaraj.steadyflow.webhook.delivery;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code steadyflow.delivery.*}. The default is a starting point, not a measured value.
 *
 * @param maxAge how long after it was created, or last requeued, a delivery may still be held back by an open
 *               circuit or a full bulkhead. At that age it is dead-lettered instead (ADR 0024). Keep it well
 *               above {@code steadyflow.circuit.open-cap}, so a held delivery sees several probes first.
 */
@ConfigurationProperties("steadyflow.delivery")
public record DeliveryProperties(@DefaultValue("24h") Duration maxAge) {

    public DeliveryProperties {
        if (maxAge.isNegative() || maxAge.isZero()) {
            throw new IllegalArgumentException("steadyflow.delivery.max-age must be positive, was " + maxAge);
        }
    }
}

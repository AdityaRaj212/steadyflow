package dev.adityaraj.steadyflow.webhook.delivery;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** {@code steadyflow.http.*}: outbound delivery limits (design.md section 10, ADR 0015). */
@ConfigurationProperties("steadyflow.http")
public record DeliveryHttpProperties(
        @DefaultValue("5s") Duration connectTimeout,
        @DefaultValue("10s") Duration requestTimeout,
        @DefaultValue("1024") int maxResponseBytes) {

    public DeliveryHttpProperties {
        if (connectTimeout.isNegative() || connectTimeout.isZero()
                || requestTimeout.isNegative() || requestTimeout.isZero()) {
            throw new IllegalArgumentException("steadyflow.http timeouts must be positive");
        }
        if (maxResponseBytes < 0) {
            throw new IllegalArgumentException("steadyflow.http.max-response-bytes must not be negative");
        }
    }
}

package dev.adityaraj.steadyflow.webhook.endpoint;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code steadyflow.secrets.*}: signing-secret rotation (ADR 0025). The defaults are starting points, not
 * measured values.
 *
 * @param rotationGrace how long older secrets stay valid after a rotation, by default and at most. A request
 *                      may ask for less, down to zero.
 * @param maxActive     how many secrets an endpoint may have active after a rotation. Each one costs an HMAC
 *                      and a header entry on every delivery. At least 2, or no rotation could keep a grace period.
 */
@ConfigurationProperties("steadyflow.secrets")
public record SecretRotationProperties(@DefaultValue("24h") Duration rotationGrace, @DefaultValue("3") int maxActive) {

    public SecretRotationProperties {
        if (rotationGrace.isNegative() || rotationGrace.isZero()) {
            throw new IllegalArgumentException("steadyflow.secrets.rotation-grace must be positive, was " + rotationGrace);
        }
        if (maxActive < 2) {
            throw new IllegalArgumentException("steadyflow.secrets.max-active must be at least 2, was " + maxActive);
        }
    }
}

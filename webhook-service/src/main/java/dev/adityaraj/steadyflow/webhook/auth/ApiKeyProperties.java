package dev.adityaraj.steadyflow.webhook.auth;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code steadyflow.api-keys.*} (ADR 0008).
 *
 * @param lastUsedInterval a key's {@code last_used_at} is written at most once per this interval, so a busy key
 *                         doesn't add a database write to every request. It is that coarse when read back.
 */
@ConfigurationProperties("steadyflow.api-keys")
public record ApiKeyProperties(@DefaultValue("1m") Duration lastUsedInterval) {

    public ApiKeyProperties {
        if (lastUsedInterval.isNegative() || lastUsedInterval.isZero()) {
            throw new IllegalArgumentException(
                    "steadyflow.api-keys.last-used-interval must be positive, was " + lastUsedInterval);
        }
    }
}

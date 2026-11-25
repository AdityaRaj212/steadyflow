package dev.adityaraj.steadyflow.webhook.ratelimit;

import java.util.EnumMap;
import java.util.Map;

import dev.adityaraj.steadyflow.webhook.config.ConditionalOnRole;
import dev.adityaraj.steadyflow.webhook.config.Role;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * {@code steadyflow.ratelimit.rejected}, tagged with the limit that refused the request (ADR 0026): a tenant's
 * {@code ingest} or {@code management} bucket, or {@code auth_failure} for the failed-authentication throttle.
 * No tenant tag: one series per tenant would grow without bound, and the log line names the tenant.
 */
@Component
@ConditionalOnRole(Role.API)
public class RateLimitMetrics {

    public static final String REJECTED = "steadyflow.ratelimit.rejected";
    public static final String AUTH_FAILURE = "auth_failure";

    private final Map<LimitName, Counter> tenantLimits = new EnumMap<>(LimitName.class);
    private final Counter authFailures;

    public RateLimitMetrics(MeterRegistry registry) {
        for (LimitName name : LimitName.values()) {
            tenantLimits.put(name, counter(registry, name.key()));
        }
        authFailures = counter(registry, AUTH_FAILURE);
    }

    public void rejected(LimitName limit) {
        tenantLimits.get(limit).increment();
    }

    public void rejectedForFailedAuthentication() {
        authFailures.increment();
    }

    private static Counter counter(MeterRegistry registry, String limit) {
        return Counter.builder(REJECTED).tag("limit", limit)
                .description("Requests refused with 429 by a rate limit").register(registry);
    }
}

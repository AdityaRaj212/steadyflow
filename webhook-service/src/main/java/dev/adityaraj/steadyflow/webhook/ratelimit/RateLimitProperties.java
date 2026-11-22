package dev.adityaraj.steadyflow.webhook.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code steadyflow.ratelimit.*} (ADR 0017). Rates are tokens per second, bursts are bucket capacities.
 * The defaults are starting points, to be tuned from load-test measurements.
 *
 * @param ingestRate              per tenant, {@code POST /v1/events}
 * @param managementRate          per tenant, every other {@code /v1} request
 * @param authFailureRate         per client address, failed authentications (tenant or operator key)
 * @param authFailureMaxAddresses how many client addresses the failed-authentication throttle remembers
 */
@ConfigurationProperties("steadyflow.ratelimit")
public record RateLimitProperties(
        @DefaultValue("100") double ingestRate,
        @DefaultValue("200") int ingestBurst,
        @DefaultValue("20") double managementRate,
        @DefaultValue("40") int managementBurst,
        @DefaultValue("0.1") double authFailureRate,
        @DefaultValue("10") int authFailureBurst,
        @DefaultValue("10000") int authFailureMaxAddresses) {

    public RateLimitProperties {
        limit("ingest", ingestRate, ingestBurst);
        limit("management", managementRate, managementBurst);
        limit("auth-failure", authFailureRate, authFailureBurst);
        if (authFailureMaxAddresses < 1) {
            throw new IllegalArgumentException("steadyflow.ratelimit.auth-failure-max-addresses must be at least 1");
        }
    }

    /** The default for a tenant limit, used when the tenant has no override. */
    public Limit limitFor(LimitName name) {
        return switch (name) {
            case INGEST -> new Limit(ingestRate, ingestBurst);
            case MANAGEMENT -> new Limit(managementRate, managementBurst);
        };
    }

    public Limit authFailures() {
        return new Limit(authFailureRate, authFailureBurst);
    }

    private static void limit(String prefix, double rate, int burst) {
        try {
            new Limit(rate, burst);
        } catch (IllegalArgumentException e) {
            // Not chained: the message already carries the cause's text, and the setting's name is what helps.
            throw new IllegalArgumentException("steadyflow.ratelimit." + prefix + "-*: " + e.getMessage());
        }
    }
}

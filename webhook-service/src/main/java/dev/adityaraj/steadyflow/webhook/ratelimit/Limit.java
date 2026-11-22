package dev.adityaraj.steadyflow.webhook.ratelimit;

/**
 * One token bucket's settings (ADR 0017).
 *
 * @param rate  tokens added per second: the sustained request rate
 * @param burst the bucket's capacity: how many requests may arrive at once after a quiet spell
 */
public record Limit(double rate, int burst) {

    public Limit {
        if (!(rate > 0) || Double.isInfinite(rate)) {
            throw new IllegalArgumentException("rate must be a positive number of requests per second, was " + rate);
        }
        if (burst < 1) {
            throw new IllegalArgumentException("burst must be at least 1, was " + burst);
        }
    }
}

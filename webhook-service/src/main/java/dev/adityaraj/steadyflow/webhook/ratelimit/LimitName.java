package dev.adityaraj.steadyflow.webhook.ratelimit;

import java.util.Arrays;
import java.util.Optional;

/** The per-tenant limits (F-21). Each has its own bucket, so heavy ingest doesn't lock a tenant out of the API. */
public enum LimitName {
    /** {@code POST /v1/events}. */
    INGEST("ingest"),
    /** Every other {@code /v1} request: endpoints, the delivery log, requeue. */
    MANAGEMENT("management");

    private final String key;

    LimitName(String key) {
        this.key = key;
    }

    /** The name stored in the database and used in the operator API. */
    public String key() {
        return key;
    }

    public static Optional<LimitName> parse(String key) {
        return Arrays.stream(values()).filter(name -> name.key.equals(key)).findFirst();
    }
}

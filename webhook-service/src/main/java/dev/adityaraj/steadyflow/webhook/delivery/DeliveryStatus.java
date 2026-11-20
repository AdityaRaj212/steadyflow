package dev.adityaraj.steadyflow.webhook.delivery;

import dev.adityaraj.steadyflow.engine.api.Decision;

/** {@code delivery.status}: a copy of the delivery workflow's state, written by the completion hook. */
public enum DeliveryStatus {
    PENDING, RETRYING, DELIVERED, DEAD_LETTERED;

    static DeliveryStatus after(Decision decision) {
        return switch (decision) {
            case COMPLETED -> DELIVERED;
            case RETRY_SCHEDULED -> RETRYING;
            case DEAD_LETTERED -> DEAD_LETTERED;
            // A Defer carries no hook, so no hook is ever told DEFERRED.
            case DEFERRED -> throw new IllegalArgumentException("no delivery status follows a deferral");
        };
    }
}

package dev.adityaraj.steadyflow.webhook.delivery;

import java.time.Duration;
import java.time.Instant;

/**
 * How long a delivery may be held back without an attempt (ADR 0024), as a pure function. Attempts already
 * bound the time a delivery spends failing; this bounds the time it spends waiting behind an open circuit or
 * a full bulkhead, which deferral would otherwise extend forever.
 */
final class HoldLimit {

    sealed interface Hold permits DeferUntil, Expired {
    }

    /** Defer to {@code until}: the time asked for, but never past the deadline. */
    record DeferUntil(Instant until) implements Hold {
    }

    /** Held back for {@code max-age} already: give up, so the delivery is dead-lettered. */
    record Expired() implements Hold {
    }

    private HoldLimit() {
    }

    /**
     * @param heldFrom when the delivery was created, or last requeued
     * @param now      the current time, on the same (database) clock as {@code heldFrom}
     * @param wanted   when the circuit or bulkhead would have the delivery come back
     */
    static Hold decide(Instant heldFrom, Instant now, Duration maxAge, Instant wanted) {
        Instant deadline = heldFrom.plus(maxAge);
        if (!now.isBefore(deadline)) {
            return new Expired();
        }
        // Waking at the deadline gives a prompt dead-letter, instead of up to one open period later.
        return new DeferUntil(wanted.isAfter(deadline) ? deadline : wanted);
    }
}

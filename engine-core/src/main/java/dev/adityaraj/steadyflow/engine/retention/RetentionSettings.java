package dev.adityaraj.steadyflow.engine.retention;

import java.time.Duration;

/**
 * How long finished history is kept (F-23, ADR 0016). The webhook service applies the same windows to its own
 * tables, so a delivery and its engine run become eligible together.
 *
 * @param completed    how long a completed run is kept after it finished
 * @param deadLettered how long a dead-lettered run is kept after it was dead-lettered; usually longer, so there is
 *                     time to look at it and requeue it
 * @param batchSize    runs deleted per batch; each batch is one short transaction
 */
public record RetentionSettings(Duration completed, Duration deadLettered, int batchSize) {

    public RetentionSettings {
        requirePositive("completed", completed);
        requirePositive("deadLettered", deadLettered);
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be at least 1, was " + batchSize);
        }
    }

    /** The shorter window: nothing finished more recently than this is ever deleted. */
    public Duration shortest() {
        return completed.compareTo(deadLettered) <= 0 ? completed : deadLettered;
    }

    private static void requirePositive(String name, Duration value) {
        if (value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException(name + " must be positive, was " + value);
        }
    }
}

package dev.adityaraj.steadyflow.webhook.retention;

import java.time.Duration;

import dev.adityaraj.steadyflow.engine.retention.RetentionSettings;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code steadyflow.retention.*} (F-23, ADR 0016). One set of windows for the engine's history and the webhook
 * service's, so a delivery and its engine run become eligible together. The defaults are starting points, not
 * measured values.
 *
 * @param interval     how often a clean-up run starts; each run deletes everything past its window
 * @param completed    how long finished history (completed runs, delivered events) is kept
 * @param deadLettered how long dead-lettered history is kept, so there is time to look at it and requeue it
 * @param batchSize    rows of the main table deleted per batch; each batch is one short transaction
 */
@ConfigurationProperties("steadyflow.retention")
public record RetentionProperties(
        @DefaultValue("1h") Duration interval,
        @DefaultValue("7d") Duration completed,
        @DefaultValue("30d") Duration deadLettered,
        @DefaultValue("1000") int batchSize) {

    public RetentionProperties {
        if (interval.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalArgumentException("steadyflow.retention.interval must be at least 1s, was " + interval);
        }
        requirePositive("completed", completed);
        requirePositive("dead-lettered", deadLettered);
        if (batchSize < 1) {
            throw new IllegalArgumentException("steadyflow.retention.batch-size must be at least 1, was " + batchSize);
        }
    }

    public RetentionSettings toSettings() {
        return new RetentionSettings(completed, deadLettered, batchSize);
    }

    private static void requirePositive(String name, Duration value) {
        if (value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException("steadyflow.retention." + name + " must be positive, was " + value);
        }
    }
}

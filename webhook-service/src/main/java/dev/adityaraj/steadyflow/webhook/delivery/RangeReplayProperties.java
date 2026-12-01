package dev.adityaraj.steadyflow.webhook.delivery;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code steadyflow.replay.*} (ADR 0029). Together they cap how fast one range replay adds deliveries to the
 * shared queue, at about {@code batchSize} per {@code batchPause}. The defaults are starting points, not
 * measured values.
 *
 * @param batchSize  deliveries replayed per batch; each batch is one transaction
 * @param batchPause wait between full batches, by the database clock; zero means straight on
 */
@ConfigurationProperties("steadyflow.replay")
public record RangeReplayProperties(
        @DefaultValue("100") int batchSize,
        @DefaultValue("1s") Duration batchPause) {

    public RangeReplayProperties {
        if (batchSize < 1) {
            throw new IllegalArgumentException("steadyflow.replay.batch-size must be at least 1, was " + batchSize);
        }
        if (batchPause.isNegative()) {
            throw new IllegalArgumentException("steadyflow.replay.batch-pause must not be negative, was " + batchPause);
        }
    }
}

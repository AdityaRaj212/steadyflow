package dev.adityaraj.steadyflow.webhook.config;

import java.time.Duration;

import dev.adityaraj.steadyflow.worker.WorkerSettings;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** {@code steadyflow.worker.*}: concurrency and polling (design.md section 10). Used by the worker role only. */
@ConfigurationProperties("steadyflow.worker")
public record WorkerProperties(
        @DefaultValue("64") int maxInFlight,
        @DefaultValue("100ms") Duration pollIntervalMin,
        @DefaultValue("2s") Duration pollIntervalMax,
        @DefaultValue("20s") Duration shutdownGrace,
        @DefaultValue("5s") Duration releaseTimeout) {

    public WorkerSettings toSettings() {
        return new WorkerSettings(maxInFlight, pollIntervalMin, pollIntervalMax, shutdownGrace, releaseTimeout);
    }
}

package dev.adityaraj.steadyflow.webhook.config;

import java.time.Duration;

import dev.adityaraj.steadyflow.engine.api.EngineSettings;
import dev.adityaraj.steadyflow.engine.api.RetryPolicy;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** {@code steadyflow.engine.*}: lease and default per-step policy (design.md section 10). */
@ConfigurationProperties("steadyflow.engine")
public record EngineProperties(
        @DefaultValue("30s") Duration leaseDuration,
        @DefaultValue Retry retry,
        @DefaultValue("60s") Duration stepExecutionTimeout,
        @DefaultValue("1s") Duration interruptGrace) {

    public record Retry(
            @DefaultValue("1s") Duration base,
            @DefaultValue("5m") Duration cap,
            @DefaultValue("8") int maxAttempts) {
    }

    public EngineSettings toSettings() {
        return new EngineSettings(leaseDuration, new RetryPolicy(retry.base(), retry.cap(), retry.maxAttempts()),
                stepExecutionTimeout, interruptGrace);
    }
}

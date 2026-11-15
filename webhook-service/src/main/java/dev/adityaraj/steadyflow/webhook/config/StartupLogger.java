package dev.adityaraj.steadyflow.webhook.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Logs which roles this process runs, so container logs show what each instance is. */
@Component
class StartupLogger {

    private static final Logger log = LoggerFactory.getLogger(StartupLogger.class);

    private final SteadyflowProperties properties;

    StartupLogger(SteadyflowProperties properties) {
        this.properties = properties;
    }

    @EventListener(ApplicationReadyEvent.class)
    void logRoles() {
        log.info("steadyflow ready, roles={}", properties.roles());
    }
}

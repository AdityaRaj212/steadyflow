package dev.adityaraj.steadyflow.webhook.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class ApiKeyPropertiesTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ApiKeyProperties.class)
    static class PropertiesOnly {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesOnly.class);

    @Test
    void lastUsedIntervalDefaultsToOneMinute() {
        runner.run(context -> assertThat(context.getBean(ApiKeyProperties.class).lastUsedInterval())
                .isEqualTo(Duration.ofMinutes(1)));
    }

    @Test
    void bindsLastUsedInterval() {
        runner.withPropertyValues("steadyflow.api-keys.last-used-interval=5m")
                .run(context -> assertThat(context.getBean(ApiKeyProperties.class).lastUsedInterval())
                        .isEqualTo(Duration.ofMinutes(5)));
    }

    @Test
    void rejectsAZeroOrNegativeInterval() {
        for (String value : new String[] {"0s", "-1s"}) {
            runner.withPropertyValues("steadyflow.api-keys.last-used-interval=" + value)
                    .run(context -> assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("steadyflow.api-keys.last-used-interval must be positive"));
        }
    }
}

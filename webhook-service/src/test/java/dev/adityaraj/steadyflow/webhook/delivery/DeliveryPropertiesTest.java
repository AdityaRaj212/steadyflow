package dev.adityaraj.steadyflow.webhook.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class DeliveryPropertiesTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(DeliveryProperties.class)
    static class PropertiesOnly {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesOnly.class);

    @Test
    void maxAgeDefaultsTo24Hours() {
        runner.run(context -> assertThat(context.getBean(DeliveryProperties.class).maxAge()).isEqualTo(Duration.ofHours(24)));
    }

    @Test
    void bindsMaxAge() {
        runner.withPropertyValues("steadyflow.delivery.max-age=90m")
                .run(context -> assertThat(context.getBean(DeliveryProperties.class).maxAge()).isEqualTo(Duration.ofMinutes(90)));
    }

    @Test
    void rejectsAZeroOrNegativeMaxAge() {
        for (String value : new String[] {"0s", "-1s"}) {
            runner.withPropertyValues("steadyflow.delivery.max-age=" + value)
                    .run(context -> assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("steadyflow.delivery.max-age must be positive"));
        }
    }
}

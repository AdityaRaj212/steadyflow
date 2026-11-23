package dev.adityaraj.steadyflow.webhook.endpoint;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class SecretRotationPropertiesTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(SecretRotationProperties.class)
    static class PropertiesOnly {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesOnly.class);

    @Test
    void defaultsAreADayOfGraceAndThreeActiveSecrets() {
        runner.run(context -> {
            SecretRotationProperties settings = context.getBean(SecretRotationProperties.class);
            assertThat(settings.rotationGrace()).isEqualTo(Duration.ofHours(24));
            assertThat(settings.maxActive()).isEqualTo(3);
        });
    }

    @Test
    void binds() {
        runner.withPropertyValues("steadyflow.secrets.rotation-grace=2h", "steadyflow.secrets.max-active=2")
                .run(context -> {
                    SecretRotationProperties settings = context.getBean(SecretRotationProperties.class);
                    assertThat(settings.rotationGrace()).isEqualTo(Duration.ofHours(2));
                    assertThat(settings.maxActive()).isEqualTo(2);
                });
    }

    @Test
    void rejectsANonPositiveGrace() {
        for (String value : new String[] {"0s", "-1s"}) {
            runner.withPropertyValues("steadyflow.secrets.rotation-grace=" + value)
                    .run(context -> assertThat(context.getStartupFailure()).rootCause()
                            .hasMessageContaining("steadyflow.secrets.rotation-grace must be positive"));
        }
    }

    @Test
    void rejectsFewerThanTwoActiveSecrets() {
        runner.withPropertyValues("steadyflow.secrets.max-active=1")
                .run(context -> assertThat(context.getStartupFailure()).rootCause()
                        .hasMessageContaining("steadyflow.secrets.max-active must be at least 2"));
    }
}

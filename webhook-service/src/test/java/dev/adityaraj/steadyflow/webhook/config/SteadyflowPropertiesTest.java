package dev.adityaraj.steadyflow.webhook.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class SteadyflowPropertiesTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(SteadyflowProperties.class)
    static class PropertiesOnly {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesOnly.class);

    @Test
    void bindsBothRolesCaseInsensitively() {
        runner.withPropertyValues("steadyflow.roles=api,WORKER").run(context -> {
            SteadyflowProperties properties = context.getBean(SteadyflowProperties.class);
            assertThat(properties.roles()).containsExactlyInAnyOrder(Role.API, Role.WORKER);
            assertThat(properties.has(Role.API)).isTrue();
        });
    }

    @Test
    void bindsASingleRole() {
        runner.withPropertyValues("steadyflow.roles=worker").run(context -> {
            SteadyflowProperties properties = context.getBean(SteadyflowProperties.class);
            assertThat(properties.roles()).containsExactly(Role.WORKER);
            assertThat(properties.has(Role.API)).isFalse();
        });
    }

    @Test
    void rejectsAnUnknownRole() {
        runner.withPropertyValues("steadyflow.roles=api,scheduler")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void rejectsAnEmptyRoleList() {
        runner.withPropertyValues("steadyflow.roles=")
                .run(context -> assertThat(context.getStartupFailure())
                        .rootCause()
                        .hasMessageContaining("steadyflow.roles must list at least one of"));
    }

    @Test
    void rejectsAMissingRoleList() {
        runner.run(context -> assertThat(context.getStartupFailure())
                        .rootCause()
                        .hasMessageContaining("steadyflow.roles must list at least one of"));
    }
}

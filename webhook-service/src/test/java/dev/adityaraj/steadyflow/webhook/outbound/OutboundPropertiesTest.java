package dev.adityaraj.steadyflow.webhook.outbound;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class OutboundPropertiesTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(OutboundProperties.class)
    static class PropertiesOnly {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesOnly.class);

    @Test
    void theAllowlistIsEmptyByDefault() {
        runner.run(context -> assertThat(context.getBean(OutboundProperties.class).allowlist()).isEmpty());
    }

    @Test
    void bindsACommaSeparatedListAsAnEnvironmentVariableWouldGiveIt() {
        runner.withPropertyValues("steadyflow.outbound.allowlist=receiver, 127.0.0.0/8,::1")
                .run(context -> {
                    OutboundProperties settings = context.getBean(OutboundProperties.class);
                    assertThat(settings.hosts()).containsExactly("receiver");
                    assertThat(settings.ranges()).hasSize(2);
                });
    }

    @Test
    void aMalformedRangeStopsStartup() {
        runner.withPropertyValues("steadyflow.outbound.allowlist=10.0.0.0/33")
                .run(context -> assertThat(context.getStartupFailure()).rootCause()
                        .hasMessageContaining("steadyflow.outbound.allowlist"));
    }
}

package dev.adityaraj.steadyflow.webhook.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class RateLimitPropertiesTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(RateLimitProperties.class)
    static class PropertiesOnly {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesOnly.class);

    @Test
    void hasADefaultForEveryLimit() {
        runner.run(context -> {
            RateLimitProperties settings = context.getBean(RateLimitProperties.class);
            assertThat(settings.limitFor(LimitName.INGEST)).isEqualTo(new Limit(100, 200));
            assertThat(settings.limitFor(LimitName.MANAGEMENT)).isEqualTo(new Limit(20, 40));
            assertThat(settings.authFailures()).isEqualTo(new Limit(0.1, 10));
            assertThat(settings.authFailureMaxAddresses()).isEqualTo(10_000);
        });
    }

    @Test
    void bindsEachSetting() {
        runner.withPropertyValues(
                "steadyflow.ratelimit.ingest-rate=0.5", "steadyflow.ratelimit.ingest-burst=3",
                "steadyflow.ratelimit.management-rate=2", "steadyflow.ratelimit.management-burst=4",
                "steadyflow.ratelimit.auth-failure-rate=0.01", "steadyflow.ratelimit.auth-failure-burst=5",
                "steadyflow.ratelimit.auth-failure-max-addresses=7")
                .run(context -> {
                    RateLimitProperties settings = context.getBean(RateLimitProperties.class);
                    assertThat(settings.limitFor(LimitName.INGEST)).isEqualTo(new Limit(0.5, 3));
                    assertThat(settings.limitFor(LimitName.MANAGEMENT)).isEqualTo(new Limit(2, 4));
                    assertThat(settings.authFailures()).isEqualTo(new Limit(0.01, 5));
                    assertThat(settings.authFailureMaxAddresses()).isEqualTo(7);
                });
    }

    @Test
    void rejectsANonPositiveRate() {
        runner.withPropertyValues("steadyflow.ratelimit.ingest-rate=0")
                .run(context -> assertThat(context.getStartupFailure()).rootCause()
                        .hasMessageContaining("steadyflow.ratelimit.ingest"));
    }

    @Test
    void rejectsABurstBelowOne() {
        runner.withPropertyValues("steadyflow.ratelimit.auth-failure-burst=0")
                .run(context -> assertThat(context.getStartupFailure()).rootCause()
                        .hasMessageContaining("steadyflow.ratelimit.auth-failure"));
    }

    @Test
    void rejectsAnEmptyAddressMap() {
        runner.withPropertyValues("steadyflow.ratelimit.auth-failure-max-addresses=0")
                .run(context -> assertThat(context.getStartupFailure()).rootCause()
                        .hasMessageContaining("steadyflow.ratelimit.auth-failure-max-addresses must be at least 1"));
    }
}

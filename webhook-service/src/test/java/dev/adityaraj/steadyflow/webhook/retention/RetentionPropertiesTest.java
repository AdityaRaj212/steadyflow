package dev.adityaraj.steadyflow.webhook.retention;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class RetentionPropertiesTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(RetentionProperties.class)
    static class PropertiesOnly {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesOnly.class);

    @Test
    void defaultsKeepAWeekOfFinishedHistoryAndAMonthOfDeadLetteredWork() {
        runner.run(context -> {
            RetentionProperties properties = context.getBean(RetentionProperties.class);
            assertThat(properties.interval()).isEqualTo(Duration.ofHours(1));
            assertThat(properties.completed()).isEqualTo(Duration.ofDays(7));
            assertThat(properties.deadLettered()).isEqualTo(Duration.ofDays(30));
            assertThat(properties.batchSize()).isEqualTo(1000);
        });
    }

    @Test
    void bindsEverySetting() {
        runner.withPropertyValues("steadyflow.retention.interval=15m", "steadyflow.retention.completed=2d",
                        "steadyflow.retention.dead-lettered=10d", "steadyflow.retention.batch-size=50")
                .run(context -> assertThat(context.getBean(RetentionProperties.class).toSettings())
                        .satisfies(s -> {
                            assertThat(s.completed()).isEqualTo(Duration.ofDays(2));
                            assertThat(s.deadLettered()).isEqualTo(Duration.ofDays(10));
                            assertThat(s.batchSize()).isEqualTo(50);
                        }));
    }

    @Test
    void rejectsValuesThatWouldDeleteEverythingOrNothingSensible() {
        String[][] invalid = {
                {"steadyflow.retention.interval=500ms", "interval must be at least 1s"},
                {"steadyflow.retention.completed=0s", "completed must be positive"},
                {"steadyflow.retention.dead-lettered=-1d", "dead-lettered must be positive"},
                {"steadyflow.retention.batch-size=0", "batch-size must be at least 1"}};
        for (String[] value : invalid) {
            runner.withPropertyValues(value[0])
                    .run(context -> assertThat(context.getStartupFailure()).rootCause().hasMessageContaining(value[1]));
        }
    }
}

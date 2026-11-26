package dev.adityaraj.steadyflow.webhook.retention;

import java.util.List;

import dev.adityaraj.steadyflow.engine.EngineMetrics;
import dev.adityaraj.steadyflow.engine.WorkflowEngine;
import dev.adityaraj.steadyflow.engine.api.EngineSettings;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.engine.internal.HistoryRepository;
import dev.adityaraj.steadyflow.engine.retention.EngineRetention;
import dev.adityaraj.steadyflow.webhook.config.ConditionalOnRole;
import dev.adityaraj.steadyflow.webhook.config.EngineProperties;
import dev.adityaraj.steadyflow.webhook.config.Role;
import dev.adityaraj.steadyflow.worker.PeriodicStarter;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Retention (F-23, ADR 0016, ADR 0027), worker role only: the engine's and the webhook service's clean-up
 * workflows, and the timer that starts each once per {@code steadyflow.retention.interval}. Only workers run
 * steps, so only they need these workflow types registered.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnRole(Role.WORKER)
class RetentionConfig {

    @Bean
    EngineRetention engineRetention(JdbcClient jdbc, TransactionTemplate engineTransactionTemplate,
                                    RetentionProperties retention, EngineMetrics metrics) {
        return new EngineRetention(new HistoryRepository(jdbc), engineTransactionTemplate, retention.toSettings(), metrics);
    }

    @Bean
    WorkflowDefinition engineRetentionWorkflow(EngineRetention step, EngineProperties engine) {
        EngineSettings settings = engine.toSettings();
        return step.definition(settings.defaultRetryPolicy(), settings.defaultExecutionTimeout());
    }

    @Bean
    WebhookRetention webhookRetention(WebhookRetentionRepository history, TransactionTemplate engineTransactionTemplate,
                                      RetentionProperties retention, EngineMetrics metrics) {
        return new WebhookRetention(history, engineTransactionTemplate, retention.toSettings(), metrics);
    }

    @Bean
    WorkflowDefinition webhookRetentionWorkflow(WebhookRetention step, EngineProperties engine) {
        EngineSettings settings = engine.toSettings();
        return step.definition(settings.defaultRetryPolicy(), settings.defaultExecutionTimeout());
    }

    @Bean
    PeriodicStarter retentionStarter(WorkflowEngine engine, RetentionProperties retention) {
        return new PeriodicStarter(engine, List.of(EngineRetention.WORKFLOW_TYPE, WebhookRetention.WORKFLOW_TYPE),
                retention.interval());
    }

    @Bean
    SmartLifecycle retentionStarterLifecycle(PeriodicStarter starter) {
        return new SmartLifecycle() {
            private volatile boolean running;

            @Override
            public void start() {
                starter.start();
                running = true;
            }

            @Override
            public void stop() {
                starter.stop();
                running = false;
            }

            @Override
            public boolean isRunning() {
                return running;
            }

            @Override
            public int getPhase() {
                // With the worker: after the web server and the database pool, stopped before them.
                return DEFAULT_PHASE + 1;
            }
        };
    }
}

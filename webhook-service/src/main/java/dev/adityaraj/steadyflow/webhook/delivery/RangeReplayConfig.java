package dev.adityaraj.steadyflow.webhook.delivery;

import dev.adityaraj.steadyflow.engine.WorkflowEngine;
import dev.adityaraj.steadyflow.engine.api.EngineSettings;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.webhook.config.EngineProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Registers the {@value RangeReplayStep#WORKFLOW_TYPE} workflow (ADR 0029). Both roles need it: the API role starts
 * range replays, and the worker role runs their batches.
 */
@Configuration(proxyBeanMethods = false)
class RangeReplayConfig {

    @Bean
    RangeReplayStep rangeReplayStep(RangeReplayRepository jobs, DeliveryRepository deliveries,
                                    ObjectProvider<WorkflowEngine> engine, TransactionTemplate engineTransactionTemplate,
                                    RangeReplayProperties settings) {
        // Lazy: the engine is built from a registry that contains this step's definition.
        return new RangeReplayStep(jobs, deliveries, engine::getObject, engineTransactionTemplate, settings);
    }

    @Bean
    WorkflowDefinition rangeReplayWorkflow(RangeReplayStep step, EngineProperties engine) {
        EngineSettings settings = engine.toSettings();
        return step.definition(settings.defaultRetryPolicy(), settings.defaultExecutionTimeout());
    }
}

package dev.adityaraj.steadyflow.webhook.config;

import java.util.List;

import dev.adityaraj.steadyflow.engine.WorkflowEngine;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.engine.api.WorkflowRegistry;
import dev.adityaraj.steadyflow.engine.internal.StepRepository;
import dev.adityaraj.steadyflow.engine.internal.TaskRepository;
import dev.adityaraj.steadyflow.engine.internal.WorkflowRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Wires the engine library (a plain Java library with no Spring Boot knowledge) into this application.
 * Every workflow type is a {@link WorkflowDefinition} bean; the registry collects them.
 */
@Configuration(proxyBeanMethods = false)
class EngineConfig {

    @Bean
    WorkflowRegistry workflowRegistry(List<WorkflowDefinition> definitions) {
        return new WorkflowRegistry(definitions);
    }

    @Bean
    TransactionTemplate engineTransactionTemplate(PlatformTransactionManager transactionManager) {
        return new TransactionTemplate(transactionManager);
    }

    @Bean
    WorkflowRepository workflowRepository(JdbcClient jdbc) {
        return new WorkflowRepository(jdbc);
    }

    @Bean
    StepRepository stepRepository(JdbcClient jdbc) {
        return new StepRepository(jdbc);
    }

    @Bean
    TaskRepository taskRepository(JdbcClient jdbc) {
        return new TaskRepository(jdbc);
    }

    @Bean
    WorkflowEngine workflowEngine(WorkflowRegistry registry, WorkflowRepository workflows, StepRepository steps,
                                  TaskRepository tasks, TransactionTemplate engineTransactionTemplate) {
        return new WorkflowEngine(registry, workflows, steps, tasks, engineTransactionTemplate);
    }
}

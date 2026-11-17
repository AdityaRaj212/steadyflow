package dev.adityaraj.steadyflow.webhook.delivery;

import java.net.http.HttpClient;
import java.time.Clock;
import java.util.List;

import dev.adityaraj.steadyflow.engine.api.RetryPolicy;
import dev.adityaraj.steadyflow.engine.api.StepDefinition;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.webhook.config.EngineProperties;
import dev.adityaraj.steadyflow.webhook.endpoint.EndpointRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers the {@code webhook.delivery} workflow with the engine. Both roles need the definition: the API
 * role starts delivery workflows, and the worker role runs them.
 */
@Configuration(proxyBeanMethods = false)
public class DeliveryConfig {

    public static final String WORKFLOW_TYPE = "webhook.delivery";

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    HttpClient webhookHttpClient(DeliveryHttpProperties http) {
        return HttpClient.newBuilder()
                .connectTimeout(http.connectTimeout())
                // NEVER is the JDK default; stated explicitly because following redirects would bypass the
                // outbound URL policy (ADR 0018) and change who receives the payload.
                .followRedirects(HttpClient.Redirect.NEVER)
                // Plain HTTP/1.1: set to HTTP/2, the JDK client attempts an upgrade on every cleartext request.
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    @Bean
    WebhookSender webhookSender(HttpClient webhookHttpClient, DeliveryHttpProperties http) {
        return new WebhookSender(webhookHttpClient, http);
    }

    @Bean
    DeliveryStep deliveryStep(DeliveryRepository deliveries, EndpointRepository endpoints, WebhookSender sender,
                              Clock clock) {
        return new DeliveryStep(deliveries, endpoints, sender, clock);
    }

    @Bean
    WorkflowDefinition deliveryWorkflow(DeliveryStep step, EngineProperties engine) {
        EngineProperties.Retry retry = engine.retry();
        return new WorkflowDefinition(WORKFLOW_TYPE, List.of(new StepDefinition("deliver", step,
                new RetryPolicy(retry.base(), retry.cap(), retry.maxAttempts()), engine.stepExecutionTimeout())));
    }
}

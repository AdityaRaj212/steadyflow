package dev.adityaraj.steadyflow.webhook.retention;

import java.time.Duration;
import java.util.List;

import dev.adityaraj.steadyflow.engine.EngineMetrics;
import dev.adityaraj.steadyflow.engine.api.RetryPolicy;
import dev.adityaraj.steadyflow.engine.api.StepContext;
import dev.adityaraj.steadyflow.engine.api.StepDefinition;
import dev.adityaraj.steadyflow.engine.api.StepHandler;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.engine.retention.RetentionSettings;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The webhook service's clean-up (F-23, ADR 0016, ADR 0027): the workflow {@value #WORKFLOW_TYPE} deletes events
 * whose deliveries all finished longer ago than their window, with those deliveries and attempts, signing
 * secrets that expired that long ago, and finished range replays (ADR 0029). Like the engine's, each step
 * execution deletes one batch and defers itself while batches come back full.
 *
 * <p>Once an event is deleted its idempotency key can be used again, and replay can no longer reach it. Both are
 * documented behaviour (F-16).
 */
public class WebhookRetention implements StepHandler {

    public static final String WORKFLOW_TYPE = "webhook.retention";

    private static final Log log = LogFactory.getLog(WebhookRetention.class);

    private final WebhookRetentionRepository history;
    private final TransactionTemplate transaction;
    private final RetentionSettings settings;
    private final EngineMetrics metrics;

    public WebhookRetention(WebhookRetentionRepository history, TransactionTemplate transaction,
                            RetentionSettings settings, EngineMetrics metrics) {
        this.history = history;
        this.transaction = transaction;
        this.settings = settings;
        this.metrics = metrics;
    }

    public WorkflowDefinition definition(RetryPolicy retry, Duration executionTimeout) {
        return new WorkflowDefinition(WORKFLOW_TYPE, List.of(new StepDefinition("delete-batch", this, retry, executionTimeout)));
    }

    @Override
    public StepResult execute(StepContext context) {
        WebhookRetentionRepository.Deleted deleted = transaction.execute(status -> history.deleteFinishedEvents(settings));
        long secrets = transaction.execute(status -> history.deleteExpiredSecrets(settings.completed(), settings.batchSize()));
        long rangeReplays = transaction.execute(status -> history.deleteFinishedRangeReplays(settings));
        // Counted after each commit (ADR 0026).
        metrics.retentionDeleted("webhook.event", deleted.events());
        metrics.retentionDeleted("webhook.delivery", deleted.deliveries());
        metrics.retentionDeleted("webhook.delivery_attempt", deleted.attempts());
        metrics.retentionDeleted("webhook.endpoint_secret", secrets);
        metrics.retentionDeleted("webhook.range_replay", rangeReplays);
        if (deleted.events() > 0 || secrets > 0 || rangeReplays > 0) {
            log.info("retention deleted a batch: events=" + deleted.events() + " deliveries=" + deleted.deliveries()
                    + " attempts=" + deleted.attempts() + " secrets=" + secrets + " rangeReplays=" + rangeReplays
                    + " workflow=" + context.workflowId());
        }
        boolean more = deleted.candidates() == settings.batchSize() || secrets == settings.batchSize()
                || rangeReplays == settings.batchSize();
        return more ? StepResult.deferNow() : StepResult.completed(null);
    }
}

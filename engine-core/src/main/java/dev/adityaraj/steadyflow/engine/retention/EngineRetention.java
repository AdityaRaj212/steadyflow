package dev.adityaraj.steadyflow.engine.retention;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import dev.adityaraj.steadyflow.engine.EngineMetrics;
import dev.adityaraj.steadyflow.engine.api.RetryPolicy;
import dev.adityaraj.steadyflow.engine.api.StepContext;
import dev.adityaraj.steadyflow.engine.api.StepDefinition;
import dev.adityaraj.steadyflow.engine.api.StepHandler;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.engine.internal.HistoryRepository;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The engine's own clean-up (F-23, ADR 0016, ADR 0027): the workflow {@value #WORKFLOW_TYPE}, started once per
 * period, deletes finished runs older than their window.
 *
 * <p>Each execution of its one step deletes one batch in one short transaction. A full batch means more may be
 * left, so the step defers itself to now: the engine gives it back to the queue without counting an attempt,
 * and the next claim, by any worker, deletes the next batch. So the engine's own loop is the batch loop. A
 * crash loses at most one uncommitted batch, the step never runs long enough to meet its timeout or to need
 * heartbeats, and between batches other work gets its turn. Deleting is idempotent, so a repeated batch is
 * harmless.
 */
public class EngineRetention implements StepHandler {

    public static final String WORKFLOW_TYPE = "engine.retention";

    private static final Log log = LogFactory.getLog(EngineRetention.class);

    private final HistoryRepository history;
    private final TransactionTemplate transaction;
    private final RetentionSettings settings;
    private final EngineMetrics metrics;

    public EngineRetention(HistoryRepository history, TransactionTemplate transaction, RetentionSettings settings,
                           EngineMetrics metrics) {
        this.history = history;
        this.transaction = transaction;
        this.settings = settings;
        this.metrics = metrics;
    }

    /** The workflow to register: one step, this handler. */
    public WorkflowDefinition definition(RetryPolicy retry, Duration executionTimeout) {
        return new WorkflowDefinition(WORKFLOW_TYPE, List.of(new StepDefinition("delete-batch", this, retry, executionTimeout)));
    }

    @Override
    public StepResult execute(StepContext context) {
        HistoryRepository.Deleted deleted = transaction.execute(status ->
                history.deleteFinished(settings.completed(), settings.deadLettered(), settings.batchSize()));
        // Counted after the commit, like every other meter (ADR 0026).
        metrics.retentionDeleted("engine.workflow_run", deleted.runs());
        metrics.retentionDeleted("engine.step_run", deleted.steps());
        metrics.retentionDeleted("engine.step_attempt", deleted.attempts());
        if (deleted.runs() > 0) {
            log.info("retention deleted a batch: runs=" + deleted.runs() + " steps=" + deleted.steps()
                    + " attempts=" + deleted.attempts() + " workflow=" + context.workflowId());
        }
        return deleted.runs() == settings.batchSize() ? StepResult.defer(Instant.now()) : StepResult.completed(null);
    }
}

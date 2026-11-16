package dev.adityaraj.steadyflow.engine;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import dev.adityaraj.steadyflow.engine.api.CompletionHook;
import dev.adityaraj.steadyflow.engine.api.Decision;
import dev.adityaraj.steadyflow.engine.api.EngineSettings;
import dev.adityaraj.steadyflow.engine.api.StepContext;
import dev.adityaraj.steadyflow.engine.api.StepDefinition;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.engine.api.StepStatus;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.engine.api.WorkflowRegistry;
import dev.adityaraj.steadyflow.engine.api.WorkflowStatus;
import dev.adityaraj.steadyflow.engine.internal.ClaimedTask;
import dev.adityaraj.steadyflow.engine.internal.StepRepository;
import dev.adityaraj.steadyflow.engine.internal.TaskKind;
import dev.adityaraj.steadyflow.engine.internal.TaskRepository;
import dev.adityaraj.steadyflow.engine.internal.WorkflowRepository;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs one claimed task: two short transactions around the handler, never one across it
 * (design.md section 5.3).
 *
 * <ol>
 *   <li>T2: record that the attempt started, and load what the handler needs.</li>
 *   <li>Run the handler with no transaction open.</li>
 *   <li>T3: fenced on the lease token, record the result, schedule what comes next, run the hook.</li>
 * </ol>
 *
 * <p>Every write in T3 is conditional on still holding the lease. If the token no longer matches,
 * {@link LeaseLostException} rolls the whole transaction back and the result is discarded.
 */
public class StepProcessor {

    private static final Log log = LogFactory.getLog(StepProcessor.class);

    private final WorkflowRegistry registry;
    private final WorkflowRepository workflows;
    private final StepRepository steps;
    private final TaskRepository tasks;
    private final TransactionTemplate transaction;
    private final EngineSettings settings;
    private final String workerId;

    public StepProcessor(WorkflowRegistry registry, WorkflowRepository workflows, StepRepository steps,
                         TaskRepository tasks, TransactionTemplate transaction, EngineSettings settings,
                         String workerId) {
        this.registry = registry;
        this.workflows = workflows;
        this.steps = steps;
        this.tasks = tasks;
        this.transaction = transaction;
        this.settings = settings;
        this.workerId = workerId;
    }

    /** Processes a claimed task to its end. Returns the decision, or empty if the lease was lost. */
    public Optional<Decision> process(ClaimedTask task) {
        if (task.kind() != TaskKind.EXECUTE) {
            throw new UnsupportedOperationException("task kind " + task.kind() + " is not supported until sagas are built");
        }
        StepContext context;
        try {
            context = transaction.execute(status -> beginAttempt(task));
        } catch (LeaseLostException e) {
            log.warn("lease lost before step ran: " + describe(task));
            return Optional.empty();
        }
        WorkflowDefinition definition = registry.get(context.workflowType());
        StepDefinition step = definition.step(task.stepIndex());

        StepResult result = runHandler(step, context);

        try {
            return Optional.of(transaction.execute(status -> record(task, definition, step, result)));
        } catch (LeaseLostException e) {
            log.warn("lease lost, result discarded: " + describe(task) + " result=" + result.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private StepContext beginAttempt(ClaimedTask task) {
        requireLease(task);
        WorkflowRepository.WorkflowRow workflow = workflows.find(task.workflowId())
                .orElseThrow(() -> new IllegalStateException("task " + task.id() + " refers to missing workflow " + task.workflowId()));
        steps.startAttempt(task.workflowId(), task.stepIndex(), task.attempt(), workerId);
        steps.setStatus(task.workflowId(), task.stepIndex(), StepStatus.RUNNING);
        List<Optional<String>> outputs = steps.outputsBefore(task.workflowId(), task.stepIndex());
        log.info("step started: " + describe(task) + " type=" + workflow.workflowType());
        return new StepContext(workflow.id(), workflow.workflowType(), task.stepIndex(), task.attempt(),
                workflow.input(), outputs);
    }

    private StepResult runHandler(StepDefinition step, StepContext context) {
        try {
            StepResult result = step.handler().execute(context);
            if (result == null) {
                return StepResult.fail("handler for step '" + step.name() + "' returned null");
            }
            return result;
        } catch (Exception e) {
            // Any exception counts as a transient failure (design.md section 5.1).
            log.warn("step threw: workflow=" + context.workflowId() + " step=" + context.stepIndex()
                    + " attempt=" + context.attempt(), e);
            return StepResult.retry(e.getClass().getName() + ": " + e.getMessage());
        }
    }

    private Decision record(ClaimedTask task, WorkflowDefinition definition, StepDefinition step, StepResult result) {
        return switch (result) {
            case StepResult.Completed completed -> {
                requireDelete(task);
                steps.finishAttempt(task.workflowId(), task.stepIndex(), task.attempt(), "COMPLETED", null);
                steps.complete(task.workflowId(), task.stepIndex(), completed.output());
                if (definition.isLastStep(task.stepIndex())) {
                    workflows.setStatus(task.workflowId(), WorkflowStatus.COMPLETED);
                    log.info("workflow completed: " + describe(task));
                } else {
                    int next = task.stepIndex() + 1;
                    steps.insertPending(task.workflowId(), next);
                    tasks.insert(task.workflowId(), next, TaskKind.EXECUTE, task.partitionKey());
                    workflows.advance(task.workflowId(), next);
                    log.info("step completed: " + describe(task) + " next=" + next);
                }
                yield finish(completed.hook(), Decision.COMPLETED);
            }
            case StepResult.Retry retry -> {
                if (task.attempt() >= step.retryPolicy().maxAttempts()) {
                    yield deadLetter(task, "RETRY", retry.error() + " (attempts exhausted)", retry.hook());
                }
                // Milestone M1 uses the policy's base delay as a fixed delay. M3 adds backoff with jitter.
                Duration delay = step.retryPolicy().base();
                if (!tasks.rescheduleFenced(task.id(), task.leaseToken(), delay)) {
                    throw new LeaseLostException(task.id(), task.leaseToken());
                }
                steps.finishAttempt(task.workflowId(), task.stepIndex(), task.attempt(), "RETRY", retry.error());
                steps.recordError(task.workflowId(), task.stepIndex(), StepStatus.PENDING, retry.error());
                log.info("step retry scheduled: " + describe(task) + " delay=" + delay + " error=" + retry.error());
                yield finish(retry.hook(), Decision.RETRY_SCHEDULED);
            }
            case StepResult.Fail fail -> deadLetter(task, "FAILED", fail.error(), fail.hook());
            case StepResult.Defer defer ->
                throw new UnsupportedOperationException("Defer is not supported until milestone M3");
        };
    }

    private Decision deadLetter(ClaimedTask task, String outcome, String error, Optional<CompletionHook> hook) {
        requireDelete(task);
        steps.finishAttempt(task.workflowId(), task.stepIndex(), task.attempt(), outcome, error);
        steps.recordError(task.workflowId(), task.stepIndex(), StepStatus.FAILED, error);
        workflows.setStatus(task.workflowId(), WorkflowStatus.DEAD_LETTERED);
        log.warn("workflow dead-lettered: " + describe(task) + " error=" + error);
        return finish(hook, Decision.DEAD_LETTERED);
    }

    private static Decision finish(Optional<CompletionHook> hook, Decision decision) {
        hook.ifPresent(h -> h.onRecorded(decision));
        return decision;
    }

    private void requireLease(ClaimedTask task) {
        if (!tasks.holdsLease(task.id(), task.leaseToken())) {
            throw new LeaseLostException(task.id(), task.leaseToken());
        }
    }

    private void requireDelete(ClaimedTask task) {
        if (!tasks.deleteFenced(task.id(), task.leaseToken())) {
            throw new LeaseLostException(task.id(), task.leaseToken());
        }
    }

    private String describe(ClaimedTask task) {
        return "workflow=" + task.workflowId() + " step=" + task.stepIndex() + " attempt=" + task.attempt()
                + " task=" + task.id() + " worker=" + workerId;
    }
}

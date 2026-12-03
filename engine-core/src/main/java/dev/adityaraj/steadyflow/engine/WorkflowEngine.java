package dev.adityaraj.steadyflow.engine;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import dev.adityaraj.steadyflow.engine.api.StepStatus;
import dev.adityaraj.steadyflow.engine.api.TaskKind;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.engine.api.WorkflowRegistry;
import dev.adityaraj.steadyflow.engine.api.WorkflowStatus;
import dev.adityaraj.steadyflow.engine.api.WorkflowView;
import dev.adityaraj.steadyflow.engine.internal.StepRepository;
import dev.adityaraj.steadyflow.engine.internal.TaskRepository;
import dev.adityaraj.steadyflow.engine.internal.WorkflowRepository;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.transaction.support.TransactionTemplate;

/** The engine's front door for callers: start a workflow, inspect one, and requeue a dead-lettered one. */
public class WorkflowEngine {

    private static final Log log = LogFactory.getLog(WorkflowEngine.class);

    /** @param created false if a run with this type and key already existed; {@code workflowId} is then that run's */
    public record StartResult(UUID workflowId, boolean created) {
    }

    /** What {@link #requeue} did. */
    public enum RequeueResult {
        REQUEUED,
        NOT_FOUND,
        /** The run exists but is not dead-lettered, so there is nothing to requeue. */
        NOT_DEAD_LETTERED
    }

    private final WorkflowRegistry registry;
    private final WorkflowRepository workflows;
    private final StepRepository steps;
    private final TaskRepository tasks;
    private final TransactionTemplate transaction;

    public WorkflowEngine(WorkflowRegistry registry, WorkflowRepository workflows, StepRepository steps,
                          TaskRepository tasks, TransactionTemplate transaction) {
        this.registry = registry;
        this.workflows = workflows;
        this.steps = steps;
        this.tasks = tasks;
        this.transaction = transaction;
    }

    /**
     * Starts a workflow, or returns the existing run for the same type and idempotency key (ADR 0009).
     *
     * <p>Runs in the caller's transaction if one is open, so a caller can commit its own rows and the
     * first task together: the task table is the outbox. Otherwise it runs in its own transaction.
     *
     * @param input JSON text; the engine stores it without reading it
     */
    public StartResult start(String workflowType, String idempotencyKey, String partitionKey, String input) {
        WorkflowDefinition definition = registry.get(workflowType);
        UUID id = UUID.randomUUID();
        return transaction.execute(status -> {
            if (!workflows.insertIfAbsent(id, definition.type(), idempotencyKey, partitionKey, input)) {
                UUID existing = workflows.findId(definition.type(), idempotencyKey);
                log.debug("workflow start repeated: type=" + workflowType + " key=" + idempotencyKey + " workflow=" + existing);
                return new StartResult(existing, false);
            }
            steps.insertPending(id, 0);
            Duration delay = definition.step(0).delay();
            tasks.insert(id, 0, TaskKind.EXECUTE, partitionKey, delay);
            log.info("workflow started: type=" + workflowType + " workflow=" + id + " partition=" + partitionKey
                    + (delay.isZero() ? "" : " firstStepDelay=" + delay));
            return new StartResult(id, true);
        });
    }

    /**
     * Starts {@code workflowType} at most once per period (ADR 0016): the idempotency key is the period's start by
     * the database clock, so however many processes call this during one period, one run is created. Periods are
     * counted from the Unix epoch, so every process agrees on the boundaries without talking to the others.
     */
    public StartResult startOncePerPeriod(String workflowType, Duration period, String partitionKey) {
        if (period.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalArgumentException("period must be at least 1 s, was " + period);
        }
        Instant periodStart = workflows.periodStart(period);
        return start(workflowType, "period:" + periodStart, partitionKey,
                "{\"period_start\":\"" + periodStart + "\"}");
    }

    /**
     * Requeues a dead-lettered run (F-5, design.md section 5.4): back to RUNNING, with a new task for the step
     * that failed. The step gets a fresh retry budget, while attempt numbers carry on from where they stopped.
     *
     * <p>A run dead-lettered because a compensation failed (ADR 0032) goes back to COMPENSATING instead, with a new
     * compensation task for that step: the steps already undone aren't undone again, and no step runs again.
     *
     * <p>Joins the caller's transaction if one is open, like {@link #start}, so a caller can reset its own
     * rows atomically. Requeueing twice is safe: the second call finds the run RUNNING and changes nothing.
     */
    public RequeueResult requeue(UUID workflowId) {
        return transaction.execute(status -> {
            Optional<WorkflowRepository.WorkflowRow> found = workflows.find(workflowId);
            if (found.isEmpty()) {
                return RequeueResult.NOT_FOUND;
            }
            WorkflowRepository.WorkflowRow run = found.get();
            int step = run.currentStep();
            // The step row says whether the run stopped on a step or on a compensation. Only a requeue changes it
            // while the run is dead-lettered, and a concurrent requeue loses the transition below.
            boolean compensation = steps.status(workflowId, step).orElse(null) == StepStatus.COMPENSATION_FAILED;
            WorkflowStatus resumed = compensation ? WorkflowStatus.COMPENSATING : WorkflowStatus.RUNNING;
            // Conditional on the current status, so concurrent requeues serialise on the row and only one wins.
            if (!workflows.transition(workflowId, WorkflowStatus.DEAD_LETTERED, resumed)) {
                return RequeueResult.NOT_DEAD_LETTERED;
            }
            TaskKind kind = compensation ? TaskKind.COMPENSATE : TaskKind.EXECUTE;
            int lastAttempt = steps.lastAttempt(workflowId, step, kind);
            steps.setStatus(workflowId, step, compensation ? StepStatus.COMPENSATING : StepStatus.PENDING);
            tasks.insertRequeued(workflowId, step, kind, run.partitionKey(), lastAttempt);
            log.info("workflow requeued: workflow=" + workflowId + " type=" + run.workflowType() + " step=" + step
                    + " kind=" + kind + " lastAttempt=" + lastAttempt);
            return RequeueResult.REQUEUED;
        });
    }

    public Optional<WorkflowView> inspect(UUID workflowId) {
        return transaction.execute(status -> workflows.findHeader(workflowId).map(header -> {
            Map<Integer, List<WorkflowView.AttemptView>> attemptsByStep = steps.attempts(workflowId).stream()
                    .collect(Collectors.groupingBy(StepRepository.AttemptRow::stepIndex,
                            Collectors.mapping(a -> new WorkflowView.AttemptView(
                                    a.kind(), a.attempt(), a.workerId(), a.outcome(), a.error(),
                                    a.startedAt().toInstant(), a.finishedAt().map(t -> t.toInstant())), Collectors.toList())));
            List<WorkflowView.StepView> stepViews = new ArrayList<>();
            for (StepRepository.StepRow row : steps.steps(workflowId)) {
                stepViews.add(new WorkflowView.StepView(row.stepIndex(), row.status(), row.output(), row.lastError(),
                        attemptsByStep.getOrDefault(row.stepIndex(), List.of())));
            }
            return new WorkflowView(header.id(), header.workflowType(), header.idempotencyKey(), header.partitionKey(),
                    header.status(), header.currentStep(), header.createdAt().toInstant(), stepViews);
        }));
    }
}

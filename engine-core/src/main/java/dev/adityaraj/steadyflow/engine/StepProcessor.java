package dev.adityaraj.steadyflow.engine;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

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
 *   <li>T2: check the lease, record that the attempt started, and load what the handler needs. If the retry
 *       limit was already used up by attempts that never reported back, dead-letter here instead (S-11).</li>
 *   <li>Run the handler on its own virtual thread, with no transaction open, and wait for whichever comes
 *       first: its result, the step's execution timeout, or a stop signal from the worker ({@link Lease}).
 *       After a timeout, the interrupted handler gets a short grace to return its own result (ADR 0023).</li>
 *   <li>T3: fenced on the lease token, record the result, schedule what comes next, run the hook. If the
 *       database is unavailable, T3 is retried until the lease would have expired (S-7).</li>
 * </ol>
 *
 * <p>Every write in T3 is conditional on still holding the lease. If the token no longer matches,
 * {@link LeaseLostException} rolls the whole transaction back and the result is discarded.
 */
public class StepProcessor {

    private static final Log log = LogFactory.getLog(StepProcessor.class);

    /** What T2 decided: run the handler, or the step was dead-lettered without running it. */
    private sealed interface Begin {
        record Run(StepContext context, WorkflowDefinition definition, StepDefinition step) implements Begin {
        }

        record Exhausted() implements Begin {
        }
    }

    /** How waiting for the handler ended. */
    private sealed interface Outcome {
        /** {@code fromHandler} is false for a timeout the handler gave no result for (ADR 0023). */
        record Finished(StepResult result, boolean fromHandler) implements Outcome {
        }

        record Stopped(Lease.Stop reason) implements Outcome {
        }
    }

    private final WorkflowRegistry registry;
    private final WorkflowRepository workflows;
    private final StepRepository steps;
    private final TaskRepository tasks;
    private final TransactionTemplate transaction;
    private final EngineSettings settings;
    private final Backoff backoff;
    private final EngineMetrics metrics;
    private final String workerId;

    public StepProcessor(WorkflowRegistry registry, WorkflowRepository workflows, StepRepository steps,
                         TaskRepository tasks, TransactionTemplate transaction, EngineSettings settings,
                         Backoff backoff, EngineMetrics metrics, String workerId) {
        this.registry = registry;
        this.workflows = workflows;
        this.steps = steps;
        this.tasks = tasks;
        this.transaction = transaction;
        this.settings = settings;
        this.backoff = backoff;
        this.metrics = metrics;
        this.workerId = workerId;
    }

    /** Processes a task claimed just now, with no heartbeats. For callers that drive steps by hand. */
    public Optional<Decision> process(ClaimedTask task) {
        return process(new Lease(task, System.nanoTime() + settings.leaseDuration().toNanos()));
    }

    /**
     * Processes a claimed task to its end. Returns the decision, or empty if nothing was recorded: the lease
     * was lost, the task was returned on shutdown, or the database stayed unavailable.
     */
    public Optional<Decision> process(Lease lease) {
        Optional<Decision> decision = run(lease);
        // Counted here, after the recording transaction committed, so a rolled-back result is never counted.
        decision.ifPresent(metrics::recorded);
        return decision;
    }

    private Optional<Decision> run(Lease lease) {
        ClaimedTask task = lease.task();
        if (task.kind() != TaskKind.EXECUTE) {
            throw new UnsupportedOperationException("task kind " + task.kind() + " is not supported until sagas are built");
        }
        Begin begin;
        try {
            begin = transaction.execute(status -> beginAttempt(task));
        } catch (LeaseLostException e) {
            log.warn("lease lost before step ran: " + describe(task));
            metrics.leaseLost(EngineMetrics.LeaseLostStage.START);
            return Optional.empty();
        } catch (RuntimeException e) {
            if (!DatabaseFailures.isTransient(e)) {
                throw e;
            }
            // Nothing ran. The task comes back when its lease expires, and that claim counts as an attempt.
            log.warn("could not start step, database unavailable: " + describe(task), e);
            return Optional.empty();
        }
        if (begin instanceof Begin.Exhausted) {
            return Optional.of(Decision.DEAD_LETTERED);
        }
        Begin.Run run = (Begin.Run) begin;

        switch (runHandler(run.step(), run.context(), lease)) {
            case Outcome.Finished finished -> {
                return recordUntilLeaseExpires(lease, run, finished);
            }
            case Outcome.Stopped stopped when stopped.reason() == Lease.Stop.RELEASE -> {
                returnUnfinished(task);
                return Optional.empty();
            }
            case Outcome.Stopped stopped -> {
                log.warn("lease lost while the step ran, result discarded: " + describe(task));
                metrics.leaseLost(EngineMetrics.LeaseLostStage.RUNNING);
                return Optional.empty();
            }
        }
    }

    private Begin beginAttempt(ClaimedTask task) {
        requireLease(task);
        WorkflowRepository.WorkflowRow workflow = workflows.find(task.workflowId())
                .orElseThrow(() -> new IllegalStateException("task " + task.id() + " refers to missing workflow " + task.workflowId()));
        WorkflowDefinition definition = registry.get(workflow.workflowType());
        StepDefinition step = definition.step(task.stepIndex());
        List<Optional<String>> outputs = steps.outputsBefore(task.workflowId(), task.stepIndex());
        StepContext context = new StepContext(workflow.id(), workflow.workflowType(), task.stepIndex(), task.attempt(),
                workflow.input(), outputs);

        // Every claim counts as an attempt, so a step whose worker dies every time still reaches its limit (S-11).
        if (task.attemptsUsed() > step.retryPolicy().maxAttempts()) {
            String error = "attempts exhausted: the last attempt never reported a result (its worker crashed or lost its lease)";
            requireDelete(task);
            steps.recordError(task.workflowId(), task.stepIndex(), StepStatus.FAILED, error);
            workflows.setStatus(task.workflowId(), WorkflowStatus.DEAD_LETTERED);
            step.handler().onAttemptsExhaustedWithoutResult(context);
            log.warn("workflow dead-lettered: " + describe(task) + " error=" + error);
            return new Begin.Exhausted();
        }

        steps.startAttempt(task.workflowId(), task.stepIndex(), task.attempt(), workerId);
        steps.setStatus(task.workflowId(), task.stepIndex(), StepStatus.RUNNING);
        log.info("step started: " + describe(task) + " type=" + workflow.workflowType());
        return new Begin.Run(context, definition, step);
    }

    /**
     * Runs the handler on a fresh virtual thread and waits for the first of: its result, the execution
     * timeout, or the lease's stop signal. On timeout or stop the handler's thread is interrupted. A handler
     * that ignores interrupts keeps running, but nothing it returns is recorded.
     */
    private Outcome runHandler(StepDefinition step, StepContext context, Lease lease) {
        CompletableFuture<StepResult> result = new CompletableFuture<>();
        Thread handlerThread = Thread.ofVirtual()
                .name("steadyflow-handler-" + context.workflowId() + "-" + context.stepIndex())
                .start(() -> {
                    try {
                        result.complete(step.handler().execute(context));
                    } catch (Throwable t) {
                        result.completeExceptionally(t);
                    }
                });
        try {
            CompletableFuture.anyOf(result, lease.stopSignal())
                    .get(step.executionTimeout().toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            handlerThread.interrupt();
            return afterTimeout(result, step, context);
        } catch (ExecutionException e) {
            // The handler threw; resultOf turns that into a Retry below.
        } catch (InterruptedException e) {
            // Nothing in the engine interrupts this thread. If something does, treat it like a shutdown request.
            Thread.currentThread().interrupt();
            lease.release();
        }
        if (result.isDone()) {
            // A result that arrived together with a stop signal still counts: it is recorded, fenced as usual.
            return new Outcome.Finished(resultOf(result, step, context), true);
        }
        handlerThread.interrupt();
        return new Outcome.Stopped(lease.stopSignal().join());
    }

    /**
     * ADR 0023: after interrupting a timed-out handler, wait up to the interrupt grace for its own result, so
     * the hook it carries keeps the caller's records in step with the engine. A returned Retry gets the timeout
     * as its error, since the engine knows why the attempt ended; any other result is recorded as returned.
     * If the handler throws or doesn't return in time, the engine records a bare timeout.
     */
    private Outcome.Finished afterTimeout(CompletableFuture<StepResult> result, StepDefinition step, StepContext context) {
        String error = "step timed out after " + step.executionTimeout();
        StepResult returned;
        try {
            returned = result.get(settings.interruptGrace().toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException | ExecutionException e) {
            returned = null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            returned = null;
        }
        log.warn("step timed out: workflow=" + context.workflowId() + " step=" + context.stepIndex()
                + " attempt=" + context.attempt() + " timeout=" + step.executionTimeout()
                + " handlerResult=" + (returned == null ? "none" : returned.getClass().getSimpleName()));
        return switch (returned) {
            case null -> new Outcome.Finished(StepResult.retry(error), false);
            case StepResult.Retry retry -> new Outcome.Finished(new StepResult.Retry(error, retry.hook()), true);
            default -> new Outcome.Finished(returned, true);
        };
    }

    private StepResult resultOf(CompletableFuture<StepResult> result, StepDefinition step, StepContext context) {
        try {
            StepResult value = result.join();
            return value != null ? value : StepResult.fail("handler for step '" + step.name() + "' returned null");
        } catch (CompletionException e) {
            // Any exception counts as a transient failure (design.md section 5.1).
            Throwable cause = e.getCause();
            log.warn("step threw: workflow=" + context.workflowId() + " step=" + context.stepIndex()
                    + " attempt=" + context.attempt(), cause);
            return StepResult.retry(cause.getClass().getName() + ": " + cause.getMessage());
        }
    }

    /**
     * T3, retried while the database is unavailable but only until the lease would have expired: after that
     * another worker may own the task, and the fence would reject the result anyway. Repeating T3 is safe
     * because a committed T3 always deletes the task or moves its token (see {@link TaskRepository}).
     */
    private Optional<Decision> recordUntilLeaseExpires(Lease lease, Begin.Run run, Outcome.Finished finished) {
        ClaimedTask task = lease.task();
        StepResult result = finished.result();
        Duration pause = settings.leaseDuration().dividedBy(10);
        while (true) {
            try {
                return Optional.of(transaction.execute(status -> record(task, run, finished)));
            } catch (LeaseLostException e) {
                log.warn("lease lost, result discarded: " + describe(task) + " result=" + result.getClass().getSimpleName());
                metrics.leaseLost(EngineMetrics.LeaseLostStage.RECORD);
                return Optional.empty();
            } catch (RuntimeException e) {
                if (!DatabaseFailures.isTransient(e)) {
                    throw e;
                }
                if (System.nanoTime() + pause.toNanos() >= lease.expiresAtNanos()) {
                    log.error("result abandoned, database unavailable until the lease expired: " + describe(task), e);
                    return Optional.empty();
                }
                log.warn("could not record result, database unavailable, retrying in " + pause + ": " + describe(task), e);
                try {
                    Thread.sleep(pause);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return Optional.empty();
                }
            }
        }
    }

    private Decision record(ClaimedTask task, Begin.Run run, Outcome.Finished finished) {
        WorkflowDefinition definition = run.definition();
        StepDefinition step = run.step();
        return switch (finished.result()) {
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
                    // A delayed step (F-11) is the same insert with a later run_at, in this same transaction: the
                    // timer exists if and only if this step's result commits.
                    Duration delay = definition.step(next).delay();
                    tasks.insert(task.workflowId(), next, TaskKind.EXECUTE, task.partitionKey(), delay);
                    workflows.advance(task.workflowId(), next);
                    log.info("step completed: " + describe(task) + " next=" + next
                            + (delay.isZero() ? "" : " nextDelay=" + delay));
                }
                yield finish(completed.hook(), Decision.COMPLETED);
            }
            case StepResult.Retry retry -> {
                if (task.attemptsUsed() >= step.retryPolicy().maxAttempts()) {
                    Decision decision = deadLetter(task, "RETRY", retry.error() + " (attempts exhausted)", retry.hook());
                    if (!finished.fromHandler()) {
                        // The last attempt timed out with no result, so none of the handler's hooks ran (ADR 0023).
                        step.handler().onAttemptsExhaustedWithoutResult(run.context());
                    }
                    yield decision;
                }
                Duration delay = backoff.delayAfter(step.retryPolicy(), task.attemptsUsed());
                if (!tasks.rescheduleFenced(task.id(), task.leaseToken(), delay)) {
                    throw new LeaseLostException(task.id(), task.leaseToken());
                }
                steps.finishAttempt(task.workflowId(), task.stepIndex(), task.attempt(), "RETRY", retry.error());
                steps.recordError(task.workflowId(), task.stepIndex(), StepStatus.PENDING, retry.error());
                log.info("step retry scheduled: " + describe(task) + " delay=" + delay + " error=" + retry.error());
                yield finish(retry.hook(), Decision.RETRY_SCHEDULED);
            }
            case StepResult.Fail fail -> deadLetter(task, "FAILED", fail.error(), fail.hook());
            case StepResult.Defer defer -> {
                // "Not now, and not a failure": give the attempt back and leave no attempt row (ADR 0004).
                if (!tasks.returnUncountedFenced(task.id(), task.leaseToken(), defer.until().orElse(null))) {
                    throw new LeaseLostException(task.id(), task.leaseToken());
                }
                steps.deleteAttempt(task.workflowId(), task.stepIndex(), task.attempt());
                steps.setStatus(task.workflowId(), task.stepIndex(), StepStatus.PENDING);
                log.info("step deferred: " + describe(task) + " until=" + defer.until().map(Instant::toString).orElse("now"));
                yield Decision.DEFERRED;
            }
        };
    }

    /** Shutdown (S-6): give the task back at once, without counting the attempt this claim used. */
    private void returnUnfinished(ClaimedTask task) {
        try {
            boolean returned = Boolean.TRUE.equals(transaction.execute(status -> {
                if (!tasks.returnUncountedFenced(task.id(), task.leaseToken(), null)) {
                    return false;
                }
                steps.deleteAttempt(task.workflowId(), task.stepIndex(), task.attempt());
                steps.setStatus(task.workflowId(), task.stepIndex(), StepStatus.PENDING);
                return true;
            }));
            if (returned) {
                log.info("task returned unfinished on shutdown: " + describe(task));
            } else {
                log.warn("task not returned, lease already lost: " + describe(task));
                metrics.leaseLost(EngineMetrics.LeaseLostStage.RETURN);
            }
        } catch (RuntimeException e) {
            log.warn("could not return task, it comes back when its lease expires: " + describe(task), e);
        }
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

package dev.adityaraj.steadyflow.engine;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import dev.adityaraj.steadyflow.engine.api.Compensation;
import dev.adityaraj.steadyflow.engine.api.CompensationContext;
import dev.adityaraj.steadyflow.engine.api.CompletionHook;
import dev.adityaraj.steadyflow.engine.api.Decision;
import dev.adityaraj.steadyflow.engine.api.EngineSettings;
import dev.adityaraj.steadyflow.engine.api.RetryPolicy;
import dev.adityaraj.steadyflow.engine.api.StepContext;
import dev.adityaraj.steadyflow.engine.api.StepDefinition;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.engine.api.StepStatus;
import dev.adityaraj.steadyflow.engine.api.TaskKind;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.engine.api.WorkflowRegistry;
import dev.adityaraj.steadyflow.engine.api.WorkflowStatus;
import dev.adityaraj.steadyflow.engine.internal.ClaimedTask;
import dev.adityaraj.steadyflow.engine.internal.StepRepository;
import dev.adityaraj.steadyflow.engine.internal.TaskRepository;
import dev.adityaraj.steadyflow.engine.internal.WorkflowRepository;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs one claimed task: two short transactions around the handler, never one across it
 * (design.md section 5.3). A task runs a step, or the compensation of a completed step (sagas, ADR 0032); both go
 * through the same claim, lease, fencing, timeout and retries, each with its own handler and limits.
 *
 * <ol>
 *   <li>T2: check the lease, record that the attempt started, and load what the handler needs. If the retry
 *       limit was already used up by attempts that never reported back, fail it here instead (S-11).</li>
 *   <li>Run the handler on its own virtual thread, with no transaction open, and wait for whichever comes
 *       first: its result, the execution timeout, or a stop signal from the worker ({@link Lease}).
 *       After a timeout, the interrupted handler gets a short grace to return its own result (ADR 0023).</li>
 *   <li>T3: fenced on the lease token, record the result, schedule what comes next, run the hook. If the
 *       database is unavailable, T3 is retried until the lease would have expired (S-7).</li>
 * </ol>
 *
 * <p>A step that fails permanently starts compensating the run if an earlier step has a compensation, newest
 * first, in the same transaction that records the failure; otherwise the run is dead-lettered. A compensation that
 * fails permanently dead-letters the run half undone, for a human (ADR 0007).
 *
 * <p>Every write in T3 is conditional on still holding the lease. If the token no longer matches,
 * {@link LeaseLostException} rolls the whole transaction back and the result is discarded.
 */
public class StepProcessor {

    private static final Log log = LogFactory.getLog(StepProcessor.class);

    /**
     * What one claim runs: the step, or its compensation, with that one's own retry policy and timeout.
     * {@code onAttemptsExhaustedWithoutResult} is the step handler's callback, or nothing for a compensation.
     */
    private record Work(String name, RetryPolicy retryPolicy, Duration executionTimeout, Callable<StepResult> body,
                        Runnable onAttemptsExhaustedWithoutResult) {
    }

    /** What T2 decided: run the handler, or the attempts were used up and the failure was recorded. */
    private sealed interface Begin {
        record Run(WorkflowDefinition definition, Work work) implements Begin {
        }

        record Exhausted(Decision decision) implements Begin {
        }
    }

    /** How waiting for the handler ended. */
    private sealed interface Outcome {
        /**
         * {@code fromHandler} is false when the handler returned nothing: it threw (ADR 0033), or it timed out and
         * gave no result within the grace (ADR 0023). Its hooks then never run, so on the last attempt the engine
         * calls its no-result callback instead.
         */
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
        if (begin instanceof Begin.Exhausted exhausted) {
            return Optional.of(exhausted.decision());
        }
        Begin.Run run = (Begin.Run) begin;

        switch (runHandler(run.work(), task, lease)) {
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
        Work work = switch (task.kind()) {
            case EXECUTE -> execution(task, workflow, step);
            case COMPENSATE -> compensation(task, workflow, step);
        };

        // Every claim counts as an attempt, so work whose worker dies every time still reaches its limit (S-11).
        if (task.attemptsUsed() > work.retryPolicy().maxAttempts()) {
            String error = "attempts exhausted: the last attempt never reported a result (its worker crashed or lost its lease)";
            requireDelete(task);
            Decision decision = failPermanently(task, definition, error);
            work.onAttemptsExhaustedWithoutResult().run();
            return new Begin.Exhausted(decision);
        }

        steps.startAttempt(task.workflowId(), task.stepIndex(), task.kind(), task.attempt(), workerId);
        steps.setStatus(task.workflowId(), task.stepIndex(), runningStatus(task.kind()));
        log.info(label(task) + " started: " + describe(task) + " type=" + workflow.workflowType());
        return new Begin.Run(definition, work);
    }

    private Work execution(ClaimedTask task, WorkflowRepository.WorkflowRow workflow, StepDefinition step) {
        List<Optional<String>> outputs = steps.outputsBefore(task.workflowId(), task.stepIndex());
        StepContext context = new StepContext(workflow.id(), workflow.workflowType(), task.stepIndex(), task.attempt(),
                workflow.input(), outputs);
        return new Work(step.name(), step.retryPolicy(), step.executionTimeout(), () -> step.handler().execute(context),
                () -> step.handler().onAttemptsExhaustedWithoutResult(context));
    }

    private Work compensation(ClaimedTask task, WorkflowRepository.WorkflowRow workflow, StepDefinition step) {
        Compensation compensation = step.compensation().orElseThrow(() -> new IllegalStateException(
                "task " + task.id() + " compensates step '" + step.name() + "' of workflow type "
                        + workflow.workflowType() + ", which has no compensation"));
        // Its own step's output too: that is usually what the undo needs, such as the booking to cancel.
        List<Optional<String>> outputs = steps.outputsBefore(task.workflowId(), task.stepIndex() + 1);
        CompensationContext context = new CompensationContext(workflow.id(), workflow.workflowType(), task.stepIndex(),
                task.attempt(), workflow.input(), outputs);
        return new Work(step.name() + " (compensation)", compensation.retryPolicy(), compensation.executionTimeout(),
                () -> compensation.handler().compensate(context), () -> {
                });
    }

    /**
     * Runs the handler on a fresh virtual thread and waits for the first of: its result, the execution
     * timeout, or the lease's stop signal. On timeout or stop the handler's thread is interrupted. A handler
     * that ignores interrupts keeps running, but nothing it returns is recorded.
     */
    private Outcome runHandler(Work work, ClaimedTask task, Lease lease) {
        CompletableFuture<StepResult> result = new CompletableFuture<>();
        Thread handlerThread = Thread.ofVirtual()
                .name("steadyflow-handler-" + task.workflowId() + "-" + task.stepIndex()
                        + (task.kind() == TaskKind.COMPENSATE ? "-compensate" : ""))
                .start(() -> {
                    try {
                        result.complete(work.body().call());
                    } catch (Throwable t) {
                        result.completeExceptionally(t);
                    }
                });
        try {
            CompletableFuture.anyOf(result, lease.stopSignal())
                    .get(work.executionTimeout().toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            handlerThread.interrupt();
            return afterTimeout(result, work, task);
        } catch (ExecutionException e) {
            // The handler threw; resultOf turns that into a Retry below.
        } catch (InterruptedException e) {
            // Nothing in the engine interrupts this thread. If something does, treat it like a shutdown request.
            Thread.currentThread().interrupt();
            lease.release();
        }
        if (result.isDone()) {
            // A result that arrived together with a stop signal still counts: it is recorded, fenced as usual.
            return resultOf(result, work, task);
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
    private Outcome.Finished afterTimeout(CompletableFuture<StepResult> result, Work work, ClaimedTask task) {
        String error = label(task) + " timed out after " + work.executionTimeout();
        StepResult returned;
        try {
            returned = result.get(settings.interruptGrace().toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException | ExecutionException e) {
            returned = null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            returned = null;
        }
        log.warn(label(task) + " timed out: " + describe(task) + " timeout=" + work.executionTimeout()
                + " handlerResult=" + (returned == null ? "none" : returned.getClass().getSimpleName()));
        return switch (returned) {
            case null -> new Outcome.Finished(StepResult.retry(error), false);
            case StepResult.Retry retry -> new Outcome.Finished(new StepResult.Retry(error, retry.hook()), true);
            default -> new Outcome.Finished(returned, true);
        };
    }

    private Outcome.Finished resultOf(CompletableFuture<StepResult> result, Work work, ClaimedTask task) {
        try {
            StepResult value = result.join();
            // A null is the handler's own (wrong) answer, so it is recorded as a Fail, not as "no result".
            return new Outcome.Finished(
                    value != null ? value : StepResult.fail("handler for '" + work.name() + "' returned null"), true);
        } catch (CompletionException e) {
            // Any exception counts as a transient failure (design.md section 5.1). It carries no hook, so it is an
            // attempt without a result (ADR 0033): if it was the last one, the no-result callback tells the caller.
            Throwable cause = e.getCause();
            log.warn(label(task) + " threw: " + describe(task), cause);
            return new Outcome.Finished(StepResult.retry(cause.getClass().getName() + ": " + cause.getMessage()), false);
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
        Work work = run.work();
        return switch (finished.result()) {
            case StepResult.Completed completed -> {
                requireDelete(task);
                steps.finishAttempt(task.workflowId(), task.stepIndex(), task.kind(), task.attempt(), "COMPLETED", null);
                Decision decision = switch (task.kind()) {
                    case EXECUTE -> stepCompleted(task, definition, completed.output());
                    case COMPENSATE -> compensationCompleted(task, definition);
                };
                yield finish(completed.hook(), decision);
            }
            case StepResult.Retry retry -> {
                if (task.attemptsUsed() >= work.retryPolicy().maxAttempts()) {
                    Decision decision = permanentFailure(task, definition, "RETRY", retry.error() + " (attempts exhausted)", retry.hook());
                    if (!finished.fromHandler()) {
                        // The last attempt threw or timed out with no result, so none of the handler's hooks ran
                        // (ADR 0023, ADR 0033).
                        work.onAttemptsExhaustedWithoutResult().run();
                    }
                    yield decision;
                }
                Duration delay = backoff.delayAfter(work.retryPolicy(), task.attemptsUsed());
                if (!tasks.rescheduleFenced(task.id(), task.leaseToken(), delay)) {
                    throw new LeaseLostException(task.id(), task.leaseToken());
                }
                steps.finishAttempt(task.workflowId(), task.stepIndex(), task.kind(), task.attempt(), "RETRY", retry.error());
                steps.recordError(task.workflowId(), task.stepIndex(), waitingStatus(task.kind()), retry.error());
                log.info(label(task) + " retry scheduled: " + describe(task) + " delay=" + delay + " error=" + retry.error());
                yield finish(retry.hook(), Decision.RETRY_SCHEDULED);
            }
            case StepResult.Fail fail -> permanentFailure(task, definition, "FAILED", fail.error(), fail.hook());
            case StepResult.Defer defer -> {
                // "Not now, and not a failure": give the attempt back and leave no attempt row (ADR 0004).
                if (!tasks.returnUncountedFenced(task.id(), task.leaseToken(), defer.until().orElse(null))) {
                    throw new LeaseLostException(task.id(), task.leaseToken());
                }
                steps.deleteAttempt(task.workflowId(), task.stepIndex(), task.kind(), task.attempt());
                steps.setStatus(task.workflowId(), task.stepIndex(), waitingStatus(task.kind()));
                log.info(label(task) + " deferred: " + describe(task) + " until=" + defer.until().map(Instant::toString).orElse("now"));
                yield Decision.DEFERRED;
            }
        };
    }

    private Decision stepCompleted(ClaimedTask task, WorkflowDefinition definition, String output) {
        steps.complete(task.workflowId(), task.stepIndex(), output);
        if (definition.isLastStep(task.stepIndex())) {
            workflows.setStatus(task.workflowId(), WorkflowStatus.COMPLETED);
            log.info("workflow completed: " + describe(task));
            return Decision.COMPLETED;
        }
        int next = task.stepIndex() + 1;
        steps.insertPending(task.workflowId(), next);
        // A delayed step (F-11) is the same insert with a later run_at, in this same transaction: the
        // timer exists if and only if this step's result commits.
        Duration delay = definition.step(next).delay();
        tasks.insert(task.workflowId(), next, TaskKind.EXECUTE, task.partitionKey(), delay);
        workflows.advance(task.workflowId(), next);
        log.info("step completed: " + describe(task) + " next=" + next + (delay.isZero() ? "" : " nextDelay=" + delay));
        return Decision.COMPLETED;
    }

    /** ADR 0032: undo the next earlier step that has a compensation, or, if none is left, the run is compensated. */
    private Decision compensationCompleted(ClaimedTask task, WorkflowDefinition definition) {
        steps.compensated(task.workflowId(), task.stepIndex());
        OptionalInt previous = definition.lastCompensableBefore(task.stepIndex());
        if (previous.isPresent()) {
            scheduleCompensation(task, previous.getAsInt());
            log.info("compensation completed: " + describe(task) + " next=" + previous.getAsInt());
        } else {
            workflows.setStatus(task.workflowId(), WorkflowStatus.COMPENSATED);
            log.info("workflow compensated: " + describe(task));
        }
        return Decision.COMPENSATED;
    }

    /** Shutdown (S-6): give the task back at once, without counting the attempt this claim used. */
    private void returnUnfinished(ClaimedTask task) {
        try {
            boolean returned = Boolean.TRUE.equals(transaction.execute(status -> {
                if (!tasks.returnUncountedFenced(task.id(), task.leaseToken(), null)) {
                    return false;
                }
                steps.deleteAttempt(task.workflowId(), task.stepIndex(), task.kind(), task.attempt());
                steps.setStatus(task.workflowId(), task.stepIndex(), waitingStatus(task.kind()));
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

    private Decision permanentFailure(ClaimedTask task, WorkflowDefinition definition, String outcome, String error,
                                      Optional<CompletionHook> hook) {
        requireDelete(task);
        steps.finishAttempt(task.workflowId(), task.stepIndex(), task.kind(), task.attempt(), outcome, error);
        return finish(hook, failPermanently(task, definition, error));
    }

    /**
     * Records a permanent failure; the task is already deleted. A step's failure starts compensating the run if an
     * earlier step has a compensation (ADR 0032), or dead-letters it. A compensation's failure dead-letters the run
     * half undone, and marks the step so that requeue resumes compensating there.
     */
    private Decision failPermanently(ClaimedTask task, WorkflowDefinition definition, String error) {
        if (task.kind() == TaskKind.COMPENSATE) {
            steps.recordError(task.workflowId(), task.stepIndex(), StepStatus.COMPENSATION_FAILED, error);
            workflows.setStatus(task.workflowId(), WorkflowStatus.DEAD_LETTERED);
            log.warn("compensation failed, workflow dead-lettered half undone: " + describe(task) + " error=" + error);
            return Decision.DEAD_LETTERED;
        }
        steps.recordError(task.workflowId(), task.stepIndex(), StepStatus.FAILED, error);
        OptionalInt previous = definition.lastCompensableBefore(task.stepIndex());
        if (previous.isEmpty()) {
            workflows.setStatus(task.workflowId(), WorkflowStatus.DEAD_LETTERED);
            log.warn("workflow dead-lettered: " + describe(task) + " error=" + error);
            return Decision.DEAD_LETTERED;
        }
        // The failed step itself isn't undone: it didn't complete (ADR 0007).
        workflows.setStatus(task.workflowId(), WorkflowStatus.COMPENSATING);
        scheduleCompensation(task, previous.getAsInt());
        log.warn("step failed, workflow compensating: " + describe(task) + " compensateFrom=" + previous.getAsInt()
                + " error=" + error);
        return Decision.COMPENSATING;
    }

    /** Due at once: a step's delay doesn't apply to its undo. The caller has deleted this run's current task. */
    private void scheduleCompensation(ClaimedTask task, int stepIndex) {
        steps.setStatus(task.workflowId(), stepIndex, StepStatus.COMPENSATING);
        tasks.insert(task.workflowId(), stepIndex, TaskKind.COMPENSATE, task.partitionKey());
        workflows.advance(task.workflowId(), stepIndex);
    }

    private static StepStatus runningStatus(TaskKind kind) {
        return kind == TaskKind.EXECUTE ? StepStatus.RUNNING : StepStatus.COMPENSATING;
    }

    /** The status while a task waits for its next attempt: a retry, a Defer, or a shutdown. */
    private static StepStatus waitingStatus(TaskKind kind) {
        return kind == TaskKind.EXECUTE ? StepStatus.PENDING : StepStatus.COMPENSATING;
    }

    private static String label(ClaimedTask task) {
        return task.kind() == TaskKind.EXECUTE ? "step" : "compensation";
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
        return "workflow=" + task.workflowId() + " step=" + task.stepIndex() + " kind=" + task.kind()
                + " attempt=" + task.attempt() + " task=" + task.id() + " worker=" + workerId;
    }
}

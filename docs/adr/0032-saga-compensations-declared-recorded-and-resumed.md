# 0032. Sagas: how compensations are declared, recorded and resumed

- Status: Accepted (2026-12-03)
- Date: 2026-12-03
- Builds on [ADR 0007](0007-orchestrated-sequential-saga-compensation.md), which stands: orchestrated, sequential, newest first, and compensations are tasks.

## Context

F-15 (Could) asks for sagas. ADR 0007 and design D5 chose the model: when a step fails permanently, the engine runs a COMPENSATE task for each earlier completed step that has a compensation, newest first, then marks the run `COMPENSATED`. A compensation that exhausts its retries dead-letters the run, and requeue resumes compensating where it stopped. Requirements invariant 5: compensations run only for completed steps, in reverse order.

The schema was drawn with this in mind: `task.kind` is `EXECUTE` or `COMPENSATE`, and `workflow_run.status` allows `COMPENSATING` and `COMPENSATED`. Today `StepProcessor` throws on a COMPENSATE task. Building it showed five questions ADR 0007 leaves open:

1. **How a step declares its compensation, and what the compensation sees.** A step's handler gets a `StepContext` with the outputs of the steps *before* it. An undo needs the step's *own* output (the booking ID to cancel). And `StepContext.idempotencyKey()` is `workflowId:stepIndex`. If a compensation reused it, a downstream system that deduplicates on that key would drop the cancel as a repeat of the booking.
2. **Where a compensation's attempts are recorded.** `step_attempt` is unique on `(workflow_id, step_index, attempt)`. A new COMPENSATE task starts at attempt 1, which collides with the step's first execution.
3. **How requeue knows to resume compensating.** A dead-lettered run looks the same whether a step or a compensation failed, but requeue must insert an EXECUTE task in one case and a COMPENSATE task in the other.
4. **What hooks and metrics are told.** A hook receives a `Decision`, and the metrics count one counter per `Decision`. "Started compensating" and "a compensation completed" are neither `COMPLETED` nor `DEAD_LETTERED`. The webhook service maps `Decision` to a delivery status with an exhaustive `switch`, so a new value fails its compile until it handles it.
5. **How long a `COMPENSATED` run is kept.** Retention (ADR 0016) deletes `COMPLETED` and `DEAD_LETTERED` runs, each after its own window. A `COMPENSATED` run would never be deleted.

## Options considered

**Question 1, declaring a compensation.**
1. **Reuse `StepHandler` and `StepContext`.** No new types. But the context lacks the step's own output, and its idempotency key is the step's.
2. **A `CompensationHandler` with its own `CompensationContext`, set on the step with `StepDefinition.withCompensation(handler, retryPolicy, executionTimeout)`.** The context carries the outputs of steps 0 to the compensated step *inclusive*, the step's own output, and the key `workflowId:stepIndex:compensate`. The compensation has its own retry policy and timeout, because an undo often has different limits than the action.
3. **A compensation as a separate workflow started on failure.** Its own run, history and retries, but two runs to follow for one saga, and the reverse-order guarantee spread across them.

**Question 2, recording attempts.**
1. **Add `kind` to `step_attempt`** (migration V5): `kind text NOT NULL DEFAULT 'EXECUTE'`, and the unique key becomes `(workflow_id, step_index, kind, attempt)`. History reads "execute 1, 2, 3; compensate 1, 2".
2. **Continue the step's attempt numbers into its compensation**, as requeue does (ADR 0022). No migration, but the history can't tell the attempts apart, and the compensation's retry budget would be offset from the step's.

**Question 3, resuming on requeue.**
1. **Read it from `step_run`.** Compensation states go on the step: `COMPENSATING` while its compensation is pending or running, `COMPENSATED` when done, `COMPENSATION_FAILED` when it dead-lettered the run. Requeue looks at the run's current step: `COMPENSATION_FAILED` means resume compensating, anything else means retry the step as today.
2. **A flag or extra column on `workflow_run`.** A migration, and it says again what the step row already says.
3. **A separate run status such as `COMPENSATION_FAILED`.** Clearer at a glance, but the dead-letter gauge, retention and the webhook service's dead-letter listing all mean "needs a human" by `DEAD_LETTERED`. A failed saga would be hidden from all three, or each would need changing.

**Question 4, decisions.**
1. **Two new `Decision` values:** `COMPENSATING` (a step failed permanently and the run started compensating) and `COMPENSATED` (one compensation completed). A compensation's retry is `RETRY_SCHEDULED`, and its permanent failure is `DEAD_LETTERED`, as for a step. Each new value gets a counter.
2. **Reuse `DEAD_LETTERED` and `COMPLETED`.** No change outside the engine, but a hook told `DEAD_LETTERED` for a run that is compensating would be wrong, and the counters would mix the two.

**Question 5, retention.**
1. **Delete `COMPENSATED` runs after the completed window.** The run is finished and nothing is left to do: it can't be requeued.
2. **After the dead-lettered window.** That window is longer so a human has time to requeue, which doesn't apply.
3. **A third window setting.** Another setting with no case for it yet.

## Decision

Option 2 for question 1, and option 1 for each of questions 2 to 5.

**Starting compensation.** A step fails permanently in three ways:
- its handler returns `Fail`;
- its last attempt returns `Retry` or times out;
- its attempts run out without a result.

In each case, the transaction that records the failure also looks for the highest earlier step with a compensation. Steps run one at a time, so every earlier step has completed. If there is none, the run is dead-lettered as today. Otherwise, in that same transaction:
- the run becomes `COMPENSATING`, with `current_step` set to that step;
- the step goes to `COMPENSATING`;
- a COMPENSATE task for it is inserted, due at once;
- the failed step stays `FAILED` and is never compensated (ADR 0007, option 4).

A step's `delay` doesn't apply to its compensation.

**Running a compensation.** It is processed like a step: claim, lease, fencing token, heartbeats, timeout and interrupt grace, with the compensation's retry policy. Its result is recorded fenced in one transaction.
- **`Completed`:** the step becomes `COMPENSATED`. The next earlier step with a compensation gets its COMPENSATE task, or, if none is left, the run becomes `COMPENSATED`. Any output is ignored.
- **`Retry`:** retried, or treated as `Fail` once its attempts are used up.
- **`Fail`, or attempts used up:** the step becomes `COMPENSATION_FAILED` and the run `DEAD_LETTERED`. A half-undone saga needs a human (ADR 0007).
- **`Defer`:** as for a step.

**Requeue.** If the run's current step is `COMPENSATION_FAILED`, the run goes back to `COMPENSATING`. The step goes back to `COMPENSATING`, and its COMPENSATE task gets a fresh retry budget, with attempt numbers continuing (ADR 0022). Steps already `COMPENSATED` aren't touched. Any other dead-lettered run is requeued as today.

**Recording and inspection.** Migration V5 adds `step_attempt.kind` and changes the unique key, as in question 2. `StepStatus` gains `COMPENSATING`, `COMPENSATED` and `COMPENSATION_FAILED`; the column is text, so it needs no migration. Each attempt in `WorkflowView` shows its kind.

**Decisions and metrics.** `Decision.COMPENSATING` and `Decision.COMPENSATED` are added, with counters `steadyflow.tasks.compensating` and `steadyflow.tasks.compensated`. The webhook service's `DeliveryStatus` throws for both, as it does for `DEFERRED`, because the delivery workflow declares no compensation. That one forced `case` is the only change outside the engine.

**Retention.** `COMPENSATED` runs are deleted after the completed window.

**The example.** The webhook service has no natural saga (design D5), so F-15 is shown with a trip-booking workflow in the engine's tests. Its steps, with fake in-memory services:
1. reserve a flight (undo: cancel it);
2. reserve a hotel (undo: cancel it);
3. send a confirmation email (no undo);
4. charge a card, which fails.

The expected outcome: the hotel is cancelled, then the flight, the email is skipped, and the charge isn't compensated.

**Tests**, written with the code, in engine-core and engine-worker against PostgreSQL:
- a permanent failure compensates the completed steps newest first, skips steps without a compensation, and ends `COMPENSATED`;
- the failed step is not compensated;
- a step running out of retries, or out of attempts without a result, starts compensation the same way as `Fail`;
- a failure with nothing to compensate (the first step, or no earlier step with an undo) dead-letters as today;
- a compensation that returns `Retry` is retried with its own policy, and its attempts are recorded as compensations;
- a compensation that fails dead-letters the run, and requeue resumes at that step without re-running finished compensations;
- a compensation whose worker loses its lease is fenced like a step, and the rerun is safe;
- many sagas compensated by several workers at once each show compensations only for completed steps, in reverse order (invariant 5);
- retention deletes `COMPENSATED` runs after the completed window, and the migration keeps existing attempt rows valid.

## Consequences

- No new mechanism: compensations use the task table, claim (including fair claiming, ADR 0031), lease, fencing and retries that steps use.
- Compensations must be safe to repeat, and must tolerate "nothing to undo". Execution is at-least-once, so a compensation can run twice, and a step that failed may have partly happened. The key `workflowId:stepIndex:compensate` lets a downstream system drop repeats.
- Undo order is strictly newest first and one at a time. A saga with many compensations takes as long as their sum. Parallel compensation stays rejected (ADR 0007).
- Building the new unique index on `step_attempt` blocks writes to that table while the migration runs. At the table sizes retention keeps, that is short. A large deployment would build the index `CONCURRENTLY` in a migration of its own, outside a transaction.
- A failed saga is `DEAD_LETTERED`, so it shows in the dead-letter gauge and listing with every other run that needs a human. Only its steps' states say it was compensating.
- A `CompensationHandler` gets no "attempts exhausted without a result" callback, unlike `StepHandler`. Nothing needs one yet, since the delivery workflow has no compensation.
- The webhook service compiles against two new `Decision` values it never receives.

# 0027. Retention: one batch per step run, shared windows, and a re-check against requeue

- Status: Accepted (2026-11-26)
- Date: 2026-11-26

## Context

ADR 0016 decided that each worker starts a clean-up workflow once per period, with the period as the idempotency key, and that deletes run in batches, "each batch in its own short transaction, with heartbeats between batches". Building it (M6) raised questions ADR 0016 leaves open:

- **How a step deletes many batches.** A step has an execution timeout (default 60 s, ADR 0023). A loop inside one step execution could meet it on a large backlog, and would hold a worker slot for the whole clean-up.
- **How periods are computed.** ADR 0016 says `date_trunc('hour', now())`, but `steadyflow.retention.interval` is configurable, and `date_trunc` only knows calendar units.
- **How often to tick, and with what scheduler.** ADR 0016 mentions Spring's scheduling, but the engine libraries have no Spring Boot, and the worker already uses JDK schedulers for heartbeats and gauges.
- **Two modules, two clean-ups.** The webhook service's `delivery` row points at an engine run (no foreign key, by design). Requeueing a dead-lettered delivery needs both. If the engine deleted the run while the delivery remained, requeue would fail.
- **Requeue during a clean-up.** Requeue can move a delivery from DEAD_LETTERED back to PENDING at any moment. A clean-up that decided "finished and old" from an earlier snapshot could delete a delivery that is pending again.

## Options considered

**Many batches.**

1. **A loop inside one step execution, with heartbeats.** This is ADR 0016's wording. It meets the step timeout on a large backlog unless the clean-up has its own long timeout. It holds one worker slot for the whole run, and a crash repeats work from wherever the loop was.
2. **One batch per step execution, then `Defer(now)` while a batch comes back full.** The engine already gives a deferred step back to the queue without counting an attempt (ADR 0004). The engine's own claim loop becomes the batch loop. Each execution is short, so no timeout, no heartbeats, and a crash loses at most one uncommitted batch. Between batches, other work is claimed in its turn. The cost is one claim, plus two short engine transactions, per batch, and each batch also counts as a deferral in `steadyflow.tasks.deferred`.

**Periods.** `date_trunc('hour')`, which ties the period to calendar units; or **buckets of `interval` counted from the Unix epoch**, `floor(epoch / interval) * interval`, by the database clock. Every process computes the same boundaries for any interval.

**Ticks.** Once per interval, at whatever phase each worker started; or **every `min(interval, 1 minute)`**. The second means a period starts within about a minute of its beginning while any worker is up. A tick that finds the run already started costs one conflicting insert.

**Two modules.** Separate windows per module, which can drift apart; or **one set of windows, `steadyflow.retention.*`, applied to both**. A delivery and its run are made terminal in the same transaction (the completion hook), with the same `now()`, so they become eligible at the same instant.

**Requeue.** Lock the event, then delete in one statement, which can't see a requeue that commits in between; or **lock, lock the deliveries, re-check, then delete**, as separate statements in one transaction.

## Decision

- **One batch per step execution**, deferring to now while a batch of candidates is full (option 2). Both clean-ups work this way: `engine.retention` for runs, steps and attempts, and `webhook.retention` for events, deliveries, attempts and expired signing secrets.
- **Epoch buckets of `steadyflow.retention.interval`** by the database clock, with the key `period:<period start>`. This is a generic engine feature, `WorkflowEngine.startOncePerPeriod`, which knows nothing about what it starts.
- **A JDK scheduled executor in the worker (`PeriodicStarter`)**, ticking every `min(interval, 1 minute)`. Spring's scheduling would work equally well, but the engine libraries don't use Spring Boot, and this matches the heartbeat and gauge threads.
- **One set of windows for both modules.** Defaults: completed 7d, dead-lettered 30d, interval 1h, batch 1000. These are starting points, not measurements.
- **A finished run** is COMPLETED or DEAD_LETTERED, and its `updated_at` is older than its window. `updated_at` is set by the statement that made it terminal. The engine deletes up to a batch of runs with their steps and attempts in one statement, `FOR UPDATE SKIP LOCKED`. PostgreSQL checks the foreign keys at the end of the statement.
- **A finished event** has every delivery DELIVERED or DEAD_LETTERED and older than its window. An event with no deliveries is kept for the completed window. Per batch, in one transaction:
  1. Lock candidate events, `SKIP LOCKED`.
  2. Lock their deliveries, which waits for a requeue in progress.
  3. Drop every candidate with a delivery that is no longer finished and old.
  4. Delete the rest.

  Under READ COMMITTED each statement sees what committed before it, so step 3 sees a requeue that committed while step 2 waited. Step 1 filters on the same condition. That isn't needed for safety, but without it, old unfinished events could fill every batch, be dropped by the re-check every time, and keep the step deferring for ever.
- **Requeue answers 409 and rolls back** when retention removed the delivery, or its engine run, meanwhile. Retention deletes the two in separate runs, so for a short time the run can be gone while the delivery remains.
- **Two indexes**: `engine.workflow_run (status, updated_at)` and `webhook.event (created_at)`. Without them every batch scans its table. The first also serves the dead-letter gauge's count (ADR 0026).
- `steadyflow.retention.deleted` (tag `table`) counts rows deleted, after each batch commits.

## Consequences

- An idempotency key is remembered only while its event is kept: after deletion, the same key creates a new event (F-16). Replay (F-12, when built) can reach only events inside the window. Both are documented.
- A delivery's engine run can be deleted shortly before the delivery. Requeue then answers 409, which is correct because the delivery is about to be deleted as well.
- If every worker is down for a whole period, that period gets no run. The next period's run covers it, because each run deletes everything past its window, not only what aged during its own period.
- Clean-up runs are ordinary workflows. They appear in the queue and the meters (claims, completions and one deferral per full batch), and in the history until they are deleted after the completed window too.
- Deletes leave dead rows for autovacuum. How much that costs at load is for the load baseline to show, not assumed here. Time-partitioned tables (ADR 0016, option 6) remain the next step if it matters.
- ADR 0016 stands. This ADR settles what it left open, and changes "heartbeats between batches" to "one batch per step execution", which makes heartbeats unnecessary.

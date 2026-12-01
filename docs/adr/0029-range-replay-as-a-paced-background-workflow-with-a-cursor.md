# 0029. Range replay as a paced background workflow with a cursor

- Status: Proposed
- Date: 2026-12-01

## Context

F-12 asks for replay, and design section 6.4 adds a range form: `POST /v1/endpoints/{id}/replay` with a time range and a status filter, which "selects matching deliveries and creates replays in batches, each in its own transaction". The typical use is an endpoint that was down or answered 400 for a few hours: once it is fixed, the tenant replays everything that was dead-lettered in that window. ADR 0028 decided how one delivery is replayed. Building the range form raises questions section 6.4 leaves open:

- **Where the batches run.** A window can hold many deliveries. A request that loops over batches can outlast the client's timeout, and a client that retries would start a second loop.
- **Remembering progress.** The engine keeps no state for a step between executions, and a `Defer` carries no output. A batch can also run twice: a worker can commit a batch and crash before the engine records the result.
- **What "matching" means once replays exist.** After a replay, an event has several deliveries to the same endpoint: the original and its replays. Selecting every row with the status would send an event twice if both the original and an earlier replay were dead-lettered. Selecting originals only would send again an event that a later replay already delivered.
- **The end of the window.** A `to` in the future would keep picking up deliveries created while the replay runs.
- **Two replays at once.** Two range replays over the same window, or a range replay and a single replay, could both replay the same delivery.
- **Load on other tenants.** Replays go into the one task queue that every tenant's live traffic uses, and tenant fairness (F-14) isn't built. A tenant replaying a large window could fill the queue ahead of everyone else's new deliveries.
- **A run that dead-letters.** An exception thrown by a step handler becomes a `Retry` with no hook, so when the engine gives up, the webhook service's own table isn't told.

## Options considered

**Where the batches run.**
1. **In the request, with a cap per request.** Simple, and the answer carries the result. But a large window needs many requests, each request holds a connection for all its batches, and a retried request repeats work unless every replay is idempotent on its own.
2. **A background engine workflow, one batch per step execution, deferring while a batch comes back full** (the pattern of ADR 0027). The request records the job and returns 202. The engine's claim loop is the batch loop, and a crash costs at most one uncommitted batch.

**Remembering progress.**
1. **No cursor.** Each batch looks for matching deliveries that have no replay from this job. Correct, but each batch scans the window from its start, so the whole job costs about n²/batch row visits.
2. **A keyset cursor in a webhook table**, `(created_at, id)` of the last original handled, written in the same transaction as that batch's replays. Either both commit or neither does, so a batch that runs twice starts after the last committed one.

**What matches.**
1. Every delivery row in the window with the status.
2. Originals only (`replay_of IS NULL`).
3. **Per (event, endpoint), the latest delivery**: the window and the cursor are on the originals' creation time, and the status is the status of the most recent delivery of that event to the endpoint, original or replay.

**Request idempotency.** Reuse ADR 0028's engine-run key; or **a unique constraint on the job's own row**.

## Decision

- **Option 2: a background workflow**, `webhook.range-replay`, one step, `replay-batch`. Each execution replays at most `steadyflow.replay.batch-size` deliveries (default 100) in one transaction. If the batch was full, the step defers to the database's `now()` plus `steadyflow.replay.batch-pause` (default 1 s). Otherwise it completes. Both defaults are starting points, not measurements. The pause limits how fast one range replay adds to the shared queue, to about `batch-size` per pause, until F-14 gives a real fairness rule.
- **A `webhook.range_replay` row** (migration V9) holds the request (endpoint, status, from, to), the cursor, the counts `replayed` and `skipped`, the state and the engine run's ID. Each batch locks this row `FOR UPDATE` first. So if two executions of the same step ever overlap (a zombie whose lease expired), they take turns, and the second starts from the first's committed cursor.
- **Matching is option 3.** A batch takes the next originals, in `(created_at, id)` order, created in `[from, min(to, the job's created_at))`, whose latest delivery to the endpoint has the requested status. `DEAD_LETTERED` is the default. `DELIVERED` is allowed too, for a receiver that lost data. With this rule, running the same window twice doesn't send twice: after the first run, the latest delivery of each event is the replay, which isn't dead-lettered. The end is capped at the job's creation time by the database clock, so deliveries created while it runs aren't picked up.
- **Each delivery is replayed as in ADR 0028:**
  1. Lock the event `FOR KEY SHARE`.
  2. Lock the latest delivery `FOR UPDATE`.
  3. Check that the delivery still has the status, that it is still the latest of its event and endpoint, and that the endpoint is enabled and undeleted.

  If a check fails, the delivery is skipped and counted in `skipped`. Re-checking "still the latest" after the lock serializes two range replays: the second waits for the first's lock, then sees the first's replay and skips. The engine run is keyed `replay:<delivery id>:range:<range replay id>`.
- **Lock order within a batch** is the event, then its delivery, for each delivery in turn. Retention locks events with `SKIP LOCKED` and passes over any this batch holds. It never holds a delivery this batch waits for without holding that delivery's event first, so the two can't deadlock. Two range replays lock in the same ascending order. Requeue holds one delivery and takes nothing after it.
- **Idempotency**: `Idempotency-Key` is required, and the job row is unique on `(tenant, endpoint, key)`. A repeat returns the same job with 202. The same key with a different range or status gives 409, as on ingest. The row is what the tenant reads and is kept by its own retention rule, so the key lives on the row, not on the engine run as in ADR 0028.
- **Request checks**: an unknown or deleted endpoint, or another tenant's, gives 404. A disabled endpoint gives 409. `from` and `to` are required with `from < to`, and the status must be `DELIVERED` or `DEAD_LETTERED`, else 400. If the endpoint is disabled while the job runs, the rest is skipped, so the job still ends.
- **State**: `RUNNING`, then `COMPLETED` through the hook on the step's final `Completed`, which commits with the engine run's completion. The handler catches an exception from a batch, logs it, and returns `Retry` with a hook that marks the job `FAILED` if the engine dead-letters the run. `onAttemptsExhaustedWithoutResult` also marks it `FAILED`. Progress is read with `GET /v1/endpoints/{id}/replays/{replay id}`.
- **Retention** deletes a finished job's row after the completed window, or after the dead-lettered window if it `FAILED`. These are the windows of its engine run.

## Consequences

- A range replay of any size is one request. The client polls the job for `replayed`, `skipped` and `state`.
- A replay from a range replay is an ordinary replay. It has `replay_of` set, gets its own retry budget and max-age, and has the same event ID, so receivers that deduplicate on `webhook-id` apply it once.
- A single replay of an older delivery in a chain locks that delivery, not the latest one, so it isn't serialized with a range replay. The event can then be sent twice, which ADR 0028 already allows for two single replays with different keys. Receivers deduplicate.
- The cursor follows originals' creation time, so a batch scans forward from the cursor through the `(tenant_id, endpoint_id, created_at)` index. Originals whose latest delivery doesn't match are scanned and passed over. Finding each latest delivery uses the `event_id` index. No new index is needed. I checked this in a throwaway PostgreSQL 18.7 container with 200,000 synthetic deliveries: the generic plan of the batch query is an index scan of `delivery_tenant_endpoint_created_idx`, bounded by the start and end, with an incremental sort for ties on `created_at`, and a lookup of `delivery_event_idx` per original.
- At the defaults, one range replay adds at most about 100 deliveries per second to the queue. That is a configured ceiling, not a measured throughput.
- A `FAILED` job can't be resumed through the API. A new request with a new key covers what is left, because deliveries already replayed no longer match.
- The step starts delivery runs through `WorkflowEngine`, and the engine's registry contains the step's own workflow definition. So the step gets the engine through a lazy `ObjectProvider` to break that construction cycle, not through a setter.
- The thrown-exception gap is handled here, in the handler. The engine's contract isn't changed.

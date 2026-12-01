# 0028. Replay a single delivery as a new delivery, keyed by the request

- Status: Accepted
- Date: 2026-11-30

## Context

F-12 asks for replay: send a past delivery again on request, for example after a receiver lost data or after a tenant fixed an endpoint that answered 400. Design section 6.4 decides the shape: a replay is a new `delivery` row with `replay_of` set to the original, a new delivery workflow, and the same event ID, so receivers can deduplicate (F-17). Requeue (F-5) is different: it resumes the same dead-lettered workflow. Building it raises questions section 6.4 leaves open:

- **A retried request.** `POST /v1/deliveries/{id}/replay` isn't naturally idempotent. A client that times out and retries could create two replays. Section 6.4 says the workflow is "keyed by the replay request", but not by what.
- **What can be replayed.** Replaying a delivery still in flight would send it twice at once, and the two runs would race on the endpoint's circuit and bulkhead.
- **Requeue at the same moment.** Requeue can move a DEAD_LETTERED delivery back to PENDING while a replay is checking that delivery's status.
- **Retention at the same moment.** Retention (ADR 0027) locks old events, then their deliveries, and deletes them. A replay adds a delivery to an old event.
- **The foreign key from `replay_of`.** It points back into `webhook.delivery`. Every delivery that retention deletes makes PostgreSQL look for rows referencing it, and there is no index on `replay_of`. That is a sequential scan of the table per deleted row, already today, whether or not any replay exists. In a throwaway PostgreSQL 18.7 container, the parameterised lookup the foreign key check runs used a sequential scan without an index, and an index scan with a partial index on `replay_of WHERE replay_of IS NOT NULL`.

## Options considered

**Request idempotency.**
1. **No key.** Each request creates a replay. Receivers deduplicate on `webhook-id`, so a retried request costs one more send, but the tenant sees replays it didn't mean to make.
2. **`Idempotency-Key` required, stored in a new column** with a unique constraint on `(replay_of, key)`.
3. **`Idempotency-Key` required, used as the engine workflow's idempotency key**, `replay:<delivery id>:<key>`. The engine already makes `(type, key)` unique (ADR 0009). A repeat finds the existing run, and the replay is found by `replay_of` and `workflow_id`. No new column.

**What can be replayed.** Any delivery; or **only a finished one, DELIVERED or DEAD_LETTERED**.

**Concurrency with requeue and retention.** Check the status without locks; or **lock the event (`FOR KEY SHARE`), then the delivery (`FOR UPDATE`), then check**. That is the same order as retention, which locks events before deliveries.

## Decision

- **Option 3.** `Idempotency-Key` is required, as on `POST /v1/events`. A repeat with the same key and delivery returns the same replay, with 202. The same key on another delivery is another replay.
- **Only a finished delivery can be replayed.** PENDING or RETRYING gives 409, and so does an endpoint that is disabled or deleted, because the replay would be dead-lettered at once.
- **Locks, in retention's order:**
  1. Lock the event `FOR KEY SHARE`. If retention holds it, this waits. If retention then deletes it, the answer is 409, "past its retention window". If the replay gets there first, retention's `SKIP LOCKED` passes over the event, and once the replay commits, the event has an unfinished delivery, so it isn't a candidate.
  2. Lock the delivery `FOR UPDATE`, then read its status. A requeue that committed meanwhile is seen, so a delivery being requeued isn't also replayed.

  The same lock order as retention means the two can't deadlock.
- **`replay_of` is the delivery named in the request,** which may itself be a replay, so the chain is recorded as it happened.
- **A replay is a new delivery in every respect.** It gets a fresh retry budget and its own max-age (ADR 0024), counted from its creation. It goes to the endpoint's current URL, signed with the endpoint's current secrets. The event ID and payload are unchanged; the `webhook-timestamp` is new, as on every attempt.
- **Migration V8** adds a partial index on `webhook.delivery (replay_of) WHERE replay_of IS NOT NULL`. It serves the foreign key check when retention deletes deliveries, and the repeat lookup above. It stays small, because most deliveries aren't replays.
- **Engine-level replay isn't built.** F-12 says "a past workflow or delivery". The engine has requeue for dead-lettered runs, and the only caller that needs a re-run is the webhook service, which does it by starting a new run. The engine is unchanged.
- Range replay is decided separately.

## Consequences

- A client can retry a replay request safely, as it can with ingest. The key is remembered while the replay's engine run is kept (ADR 0027), like ingest's.
- Responses for deliveries gain `replay_of`, null for an original.
- Retention deletes an event with all its deliveries, replays included, in one statement per table. PostgreSQL checks the `replay_of` foreign key at the end of each statement, so deleting a delivery and its replay together is allowed.
- A replay is rate limited by the tenant's `management` limit, like every other `/v1` route except ingest.
- A replay costs one more send to the receiver. Receivers that deduplicate on `webhook-id` apply it once.

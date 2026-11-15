# 0004. Claim work with SKIP LOCKED, leases in run_at, heartbeats and fencing tokens

- Status: Accepted (2026-11-14)
- Date: 2026-11-12

## Context

Several workers poll one `task` table (F-2, F-3). Each due task must be run by one worker at a time (S-3). A crashed worker's task must come back (S-1). A worker that stalled and lost its task must not be able to save a late result (S-2). Transactions must never stay open across a network call (CLAUDE.md). See [design.md](../design.md), D2 and section 5.3.

Verified in the PostgreSQL 18 documentation (SELECT, "The Locking Clause"): with `SKIP LOCKED`, "any selected rows that cannot be immediately locked are skipped", which "can be used to avoid lock contention with multiple consumers accessing a queue-like table". When a locking clause appears in a sub-SELECT, "the rows locked are those returned to the outer query by the sub-query".

## Options considered

1. **`FOR UPDATE SKIP LOCKED` claim, lease stored in `run_at`, heartbeats, fencing token**: PostgreSQL only. Crash recovery needs no extra component.
2. **Hold the row lock for the whole step**: keeps a transaction and a connection open during HTTP calls, so concurrency is capped at the pool size, and long transactions hold back vacuum.
3. **Advisory locks**: tied to a database session, so each task in flight pins a connection.
4. **A single dispatcher process**: a single point of failure that needs leader election.
5. **`LISTEN/NOTIFY` instead of polling**: notifications aren't stored, so ones sent while workers are down are lost. Possible later as a wake-up hint *on top of* polling.
6. **Lock-free compare-and-set claims**: correct, but busy workers collide on the same oldest rows and most of their updates fail.
7. **Redis or a broker**: out of scope, and it would split the source of truth.

## Decision

Option 1:

- **Claim** in one short transaction: select due tasks (`run_at <= now()`) ordered by `run_at` with `FOR UPDATE SKIP LOCKED`, limited to the worker's free slots. In the same statement, increment `lease_token`, set `lease_owner`, set `run_at = now() + lease_duration`, and increment `attempt`.
- **Heartbeat** every `lease_duration / 3` with one batched statement per worker, extending `run_at` only where `lease_token` still matches. Zero rows means the lease was lost, so the worker abandons the task.
- **Record results fenced**: `DELETE` (or reschedule) the task `WHERE id = :id AND lease_token = :token`. Zero rows rolls back the whole result transaction, including completion hooks.
- **Every claim counts as an attempt**, so a step that crashes its worker every time is still dead-lettered (S-11). A Defer (circuit open) gives the attempt back and writes no attempt row.
- **All lease times use the database clock** (`now()`).
- **Each step has an execution timeout**, because a heartbeat proves the process is alive, not that the step is making progress.

## Consequences

- Recovery time after a crash is at most one lease duration plus one poll interval, and can be stated exactly from configuration.
- A shorter lease recovers faster, but a long GC pause or network blip is more likely to expire a healthy worker's lease and cause a duplicate run, which at-least-once delivery permits.
- Heartbeats add one batched write per worker per interval. Webhook deliveries finish within their HTTP timeout, which is shorter than the lease, so they rely on heartbeats only for safety. Long steps rely on them for correctness.
- The `task` table is heavily inserted into and deleted from, so autovacuum behaviour is measured under load.

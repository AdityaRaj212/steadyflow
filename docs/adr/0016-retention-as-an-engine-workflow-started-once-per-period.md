# 0016. Retention as an engine workflow started once per period

- Status: Accepted (2026-11-14)
- Date: 2026-11-12

## Context

A scheduled job must delete terminal history older than a configurable window, with a longer window for dead-lettered work (F-23). Several worker processes run at once, so a plain cron job in each would run the clean-up several times in parallel. See [design.md](../design.md), D14.

## Options considered

1. **A timer on each worker starts the workflow `system.retention` with an idempotency key for the current period** (`retention:<date_trunc('hour', now())>`, using database time). Only one start per period succeeds, and the clean-up runs as an ordinary engine workflow.
2. **`@Scheduled` on every worker, uncoordinated**: harmless because deletes are idempotent, but wasteful, and it leaves no record.
3. **`@Scheduled` plus an advisory lock**: only one worker runs it, but a crash mid-run waits for the next tick, and there's no history.
4. **The ShedLock library**: the same coordination, as an extra dependency.
5. **OS cron or `pg_cron`**: outside the application, and not in the stock image.
6. **Time-partitioned tables, dropping old partitions**: much cheaper deletes at large scale, but adds partition management and composite keys.

## Decision

Option 1.
- The engine gains a small, generic "start this workflow once per period" feature.
- The engine's own retention workflow deletes terminal workflows, steps and attempts. The webhook service registers its own retention workflow for events, deliveries and attempts.
- Deletes run in batches of `retention.batch_size` rows, each batch in its own short transaction, with heartbeats between batches. Running twice is harmless.

## Consequences

- The clean-up gets leases, retries, crash recovery and history from the engine.
- Idempotency keys and replay work only within the retention window. This is documented.
- Deletes create autovacuum work, which is measured. Partitioning (option 6) is the next step if delete cost becomes a problem.
- Uses Spring's built-in scheduling, so no new dependency.

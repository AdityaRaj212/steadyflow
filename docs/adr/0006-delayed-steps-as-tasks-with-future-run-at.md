# 0006. Delayed steps as tasks with a future run_at

- Status: Accepted (2026-11-14)
- Date: 2026-11-12

## Context

Workflows can schedule delayed steps that survive restarts (F-11, Should). If every worker is down when a delay expires, the step must still run once workers return (S-12). See [design.md](../design.md), D4.

## Options considered

1. **A task with a future `run_at` in the existing `task` table**: no new component.
2. **A separate timer table plus a scheduler** that moves due timers into the queue: two places to keep consistent. Only worthwhile if the queue lived in another system.
3. **An in-memory scheduler**: timers are lost on a crash, which fails the requirement.
4. **The `pg_cron` extension**: may not be in the stock PostgreSQL image, and it is built for periodic jobs, not one timer per workflow.

## Decision

Option 1. When a step completes and the next step has a delay, the completion transaction inserts the next task with `run_at = now() + delay`. The claim query is unchanged.

## Consequences

- Timers get claiming, leases, fencing and crash recovery for free.
- Timer precision is bounded by the maximum poll interval while workers are up. If workers are down, timers fire late, but they fire.
- Many far-future tasks make the `task` table larger. The claim query uses the `run_at` index, so they don't slow it down, but they stay in the table until due.
- Timer lateness is a metric (`steadyflow.timer.lateness`).

# 0007. Orchestrated, sequential, reverse-order saga compensation

- Status: Accepted (2026-11-14)
- Date: 2026-11-12

## Context

Sagas are a Could requirement (F-15). When a multi-step workflow fails permanently, the side effects of the steps that already completed must be undone, because no transaction spans the external systems involved. Chaos invariant 5 requires compensations to run only for completed steps, in reverse order. See [design.md](../design.md), D5.

## Options considered

1. **Orchestrated, sequential, reverse order**: the engine runs one compensation at a time, from the most recent completed step backwards.
2. **Choreography**: each service listens for failure events and undoes its own work. There is no central coordinator, which is the opposite of what an engine provides.
3. **Parallel compensation**: faster, but loses the reverse-order guarantee.
4. **Also compensate the failed step**: what that would mean can't be defined in general.

## Decision

Option 1. A permanent failure in a workflow that has compensations moves it to `COMPENSATING`. A COMPENSATE task runs for each completed step that has a compensation handler, newest first, using the same task table, retries and fencing as normal steps. When none remain, the workflow is `COMPENSATED`. A compensation that exhausts its retries dead-letters the workflow, and requeue resumes compensation where it stopped.

## Consequences

- No new mechanism: compensations are tasks.
- Handlers must be safe to repeat, and compensations must tolerate "nothing to undo", because at-least-once execution means a failed step may have partly happened.
- The webhook service has no natural saga, so sagas are shown with an example workflow in the engine's tests.

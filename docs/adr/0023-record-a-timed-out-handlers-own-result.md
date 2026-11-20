# 0023. Record a timed-out handler's own result when it returns promptly

- Status: Accepted (2026-11-20)
- Date: 2026-11-20

## Context

M3 gave every step an execution timeout. When it fires, the engine interrupts the handler's thread and
records `Retry("step timed out after ...")` itself. That result has no completion hook. The M3 demo
(deploy/demo/m3.sh) showed the consequence for the webhook service:

- the `delivery_attempt` row written before the HTTP call is never finished, so the tenant's log shows
  the attempt's outcome as unknown;
- `delivery.status` is not updated. If every attempt times out, the engine dead-letters the run while
  the delivery still says PENDING. A tenant filtering for DEAD_LETTERED deliveries never finds it.

Design.md promises that the delivery log can't disagree with the engine. With the default timings the
HTTP request timeout (10s) ends a slow call long before the step timeout (60s), so this needs a handler
stuck somewhere else, but the promise should not depend on how two timeouts happen to be tuned.

`DeliveryStep` already handles the interrupt. `HttpClient.send` is interruptible, and on
`InterruptedException` the step returns `Retry` with the hook that finishes the attempt row. The
engine just never looks at that result.

## Options considered

1. **Validate configuration so the HTTP timeout is always shorter than the step timeout.** This is
   cheap, but it covers only the HTTP call, not a stall in a database read or anywhere else in the
   handler. It also leaves the engine's contract with every other handler unchanged.
2. **A new handler callback, such as `onTimedOut(context, decision)`.** This works without the
   handler's cooperation. But the handler must then rebuild its state, such as which attempt row to
   finish, from the context alone. It would also add a second way to do what completion hooks already do.
3. **After interrupting, wait briefly for the handler's own result and record it (chosen).** The engine
   waits up to a configurable `interrupt-grace` (default 1s). If the handler returns a result in that
   time, the engine records it with its hook, so the caller's tables are updated in the same fenced
   transaction as always. A returned `Retry` has its error replaced by the timeout message, because
   the engine knows why the attempt ended. A `Completed`, `Fail` or `Defer` is recorded as returned:
   the handler did finish. If nothing usable arrives in time (the handler ignores interrupts or
   throws), the engine records the bare timeout `Retry` as before. When that bare retry dead-letters
   the step, the engine also calls `StepHandler.onAttemptsExhaustedWithoutResult`. That situation is
   what the hook exists for: attempts are used up and the last one gave no result.

## Decision

Option 3. It reuses the hook mechanism instead of adding a second one, and the handler's own state
(the attempt row id) stays in the handler's closure. The fallback keeps the worst case as it was, and
it closes the dead-letter mismatch even for a handler that ignores interrupts.

## Consequences

- `EngineSettings` gains `interruptGrace` (`steadyflow.engine.interrupt-grace`, default 1s). A timed-out
  step holds its worker slot for up to that long after the timeout. The lease is still heartbeated
  meanwhile.
- The tenant's delivery log finishes a timed-out attempt with the error `step execution timeout`, and
  the delivery's status follows the engine's decision, including DEAD_LETTERED on the last attempt.
- A handler that ignores interrupts still leaves its own rows unfinished on a non-final timeout, and
  its late result is still never recorded. On the final attempt, `onAttemptsExhaustedWithoutResult`
  lets it fix its status.
- Stop signals (lease lost, shutdown release) are unchanged: whatever the handler returns after one is
  discarded, because the task is no longer this worker's to record.

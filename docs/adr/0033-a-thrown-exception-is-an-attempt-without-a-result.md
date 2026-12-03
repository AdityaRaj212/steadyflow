# 0033. A thrown exception is an attempt without a result

- Status: Accepted (2026-12-03)
- Date: 2026-12-03
- Extends [ADR 0023](0023-record-a-timed-out-handlers-own-result.md), which decided when `StepHandler.onAttemptsExhaustedWithoutResult` is called. ADR 0023's decisions stand; this adds a third case.

## Context

A step handler can end an attempt in three ways:
- it returns a `StepResult`, which may carry a completion hook;
- it runs past its timeout;
- it throws.

The engine turns an exception into `Retry` (design.md section 5.1). That `Retry` has no hook, and the engine counts it as a result *from the handler* (`Outcome.Finished(..., fromHandler = true)` in `StepProcessor.resultOf`).

So when the last attempt throws:
- the engine marks the step FAILED and dead-letters the run, or starts compensating it (ADR 0032);
- no completion hook runs, because the result has none;
- `onAttemptsExhaustedWithoutResult` isn't called either, because the engine thinks the handler gave a result.

The caller's own tables are never told. For a webhook delivery, the engine run is `DEAD_LETTERED` while `delivery.status` stays `PENDING` or `RETRYING` for ever. The delivery log then disagrees with the engine, which is the failure ADR 0023 was written to prevent for timeouts.

This was found in M7 while building range replay (ADR 0029). `RangeReplayStep` works around it: it catches the exception and returns `Retry` with a hook that marks the job FAILED if the run is dead-lettered. `DeliveryStep` has no such catch.

The realistic trigger is a database error inside the handler. Before sending, the step reads the delivery and the endpoint's secrets, asks the circuit breaker and inserts the attempt row. A connection dropped or a statement timeout on any of those, on the last attempt, leaves the delivery stuck. The step's HTTP errors don't trigger it, because they are caught and returned as `Retry` with a hook. This is inferred from the code. No test reproduces it yet; the first test below will.

## Options considered

1. **Catch in `DeliveryStep`, as `RangeReplayStep` does.** Wrap the step's body, log the exception, and return `Retry` with a hook that sets the delivery's status from the decision. If an attempt row was started, the hook also finishes it with the error.
   - Advantages: the delivery's status is right after *every* attempt (`RETRYING`, then `DEAD_LETTERED`), not only the last one, and no attempt row is left unfinished. The engine doesn't change.
   - Drawbacks:
     - it fixes one handler; every handler written later has to remember the same catch, and forgetting it fails silently;
     - it is the third copy of the pattern;
     - a catch-all in the handler sits close to swallowing an exception, though the engine still sees the `Retry`.
2. **The engine treats a thrown exception as an attempt without a result.** `resultOf` returns `fromHandler = false` for an exception. When attempts run out, the engine then calls `onAttemptsExhaustedWithoutResult`, in the same transaction that dead-letters the run or starts compensating it, as it already does for a timeout with no result.
   - Advantages:
     - a one-line change in the engine fixes every handler, including ones not written yet;
     - it matches what the callback means: the handler returned nothing;
     - `DeliveryStep` already implements the callback (it sets `DEAD_LETTERED`), so no webhook code changes.
   - Drawbacks:
     - it changes when a public callback is called, so a handler that relied on it running only after crashes and timeouts would see a new case. No handler in this repository does: only `DeliveryStep` and `RangeReplayStep` implement it, and both want this case;
     - the callback is told only at the end. While attempts remain, a delivery whose attempt threw keeps its previous status: `PENDING` on a first attempt, though a retry is scheduled. That status catches up at the end;
     - if the throw happens after the attempt row was inserted (while signing or posting), that row stays unfinished. That is the same trace a worker crash leaves (S-11), which the delivery log already shows as an attempt with no outcome.
3. **Both: the engine change, plus the catch in `DeliveryStep`.** Every handler is covered, and the delivery's status is also exact on every attempt.
   - Drawback: two mechanisms for one problem. The second buys only the `PENDING`-versus-`RETRYING` detail while retries remain, which nothing depends on. It can be added later if that detail turns out to matter.
4. **A new handler callback, `onException(context, exception, decision)`.** It gives the most information: the handler sees the exception and what the engine decided on every attempt.
   - Drawback: new public API for a need that the existing callback already covers. CLAUDE.md asks not to add abstractions for hypothetical needs.

## Decision

Option 2: a thrown exception counts as an attempt without a result.
- In `StepProcessor.resultOf`, the exception path reports `fromHandler = false`. A returned `null` stays a result from the handler: it is a programming error that the engine records as `Fail`.
- The Retry path already calls `onAttemptsExhaustedWithoutResult` when attempts run out and `fromHandler` is false, so no other engine code changes.
- Update the javadoc of `StepHandler` and `onAttemptsExhaustedWithoutResult`, and design.md section 5.1, to list the third case.
- Leave `RangeReplayStep`'s catch in place. It returns a result, so it isn't affected, and it marks the job FAILED through its hook as before. Removing it would be a separate clean-up.
- Compensations are unchanged: they have no such callback (ADR 0032), so a compensation that throws on its last attempt dead-letters the run as before, with the step `COMPENSATION_FAILED`.

It wins over option 1 because the bug is in the engine's contract, not in one handler. A handler that throws should not have to know that the engine will otherwise forget to tell it. It wins over options 3 and 4 because it is the smallest change that keeps the caller's tables in step with the engine at the point that matters: when the engine gives up.

**Tests**, written first:
- **engine-core, `ReliabilityIT`:**
  - a handler that throws on every attempt: the run is dead-lettered and the callback is called once, in the dead-letter transaction (its write commits with it);
  - a handler that throws on a non-final attempt and returns `Retry` with a hook on the last one: the hook runs, and the callback isn't called;
  - a lost lease while recording the final exception: the transaction rolls back, and the callback's write isn't there.
- **engine-core, `SagaIT`:** a step that throws on its last attempt starts compensation, and the callback is called.
- **webhook-service, a full-application IT in the style of `StepTimeoutIT`:** after the endpoint is registered, its stored URL is changed in the database to one that `URI.create` rejects. The real `DeliveryStep` then throws on every attempt, before any request. The delivery ends `DEAD_LETTERED`, the same as its engine run. The test needs no test double and no bean override.
- **Mutation check:** with `resultOf` reverted to `fromHandler = true`, the new tests must fail.

## Consequences

- A delivery's status and its engine run agree once the engine gives up, whether the last attempt returned, timed out or threw.
- Handler authors get one rule: if the engine gives up without a result from you, you are told, whatever the reason. No catch-all is needed for that.
- While retries remain after an exception, a delivery's status can lag the engine by one state (`PENDING` while a retry is scheduled). The delivery's attempts and the engine's `inspect` show what happened meanwhile.
- `onAttemptsExhaustedWithoutResult` now runs in three cases: crashes and lost leases (S-11), timeouts without a result (ADR 0023), and exceptions. Its javadoc must list all three.
- A handler that throws on every attempt still has its stack trace logged once per attempt by the engine (`resultOf`), so nothing is lost from the logs.

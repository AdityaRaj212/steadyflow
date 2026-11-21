# 0024. Dead-letter deliveries held back past a maximum age

- Status: Accepted (2026-11-21)
- Date: 2026-11-21

## Context

ADR 0012 has deliveries to an endpoint with an open circuit, or with a full bulkhead, return Defer. A deferral gives the attempt back, so a long outage doesn't use up the retry budget. That was the point, but it leaves no upper bound: if an endpoint never recovers, its deliveries are deferred forever. They never reach the dead-letter queue, so nobody is told that they failed, requeue can't act on them, and each one is claimed and deferred again once per open period indefinitely. That contradicts INV-1, the requirement that every accepted workflow reaches a terminal state once the system is healthy. Only the probe deliveries spend attempts and eventually get dead-lettered.

Retries were already bounded: `max-attempts` limits the time a delivery spends failing. Nothing bounds the time a delivery spends waiting without an attempt.

## Options considered

1. **Count deferrals and dead-letter after N.** This bounds the loop, but a count doesn't map to any time span: a bulkhead deferral lasts about a second and a circuit deferral up to `open-cap`. It also needs a write per deferral, on the engine's task or on the delivery.
2. **A generic deferral deadline in the engine.** The engine would record when a step first deferred and fail it after a configured span. That is reusable, but it adds engine schema and rules for when the clock restarts (after a real attempt, or after a requeue) for a need that only the webhook service has today.
3. **A sweeper that dead-letters an endpoint's backlog once its circuit has been open too long.** One query handles many deliveries, but it is a new background job, it races with workers that claim the same tasks, and it has to change engine state from outside the engine.
4. **Bound the delivery's age at each hold-back point (chosen).** Before deferring, the delivery step checks how long ago the delivery was created or last requeued. If that is at least `steadyflow.delivery.max-age`, it returns Fail instead of Defer, and the engine dead-letters it through the normal path. A deferral is also never scheduled past that deadline, so the delivery is dead-lettered close to `max-age` rather than up to one open period later.
5. **Drop deliveries silently after a deadline.** This contradicts F-8 and S-5: held deliveries are deferred, not dropped.

## Decision

Option 4.

- The age is measured from `coalesce(delivery.requeued_at, delivery.created_at)` using the database clock (INV-6). A new nullable column `delivery.requeued_at` is set by requeue. Otherwise a requeued delivery behind a still-open circuit would be dead-lettered again at its first claim.
- The limit applies only where a delivery would be held back: the bulkhead is full, or the circuit says to wait. A delivery that can be sent is sent, however old it is, and its retries keep their normal budget. A worker that has just won the probe always sends it, so a probe is never lost to this check.
- Defer goes to `min(wanted time, deadline)`, and the next claim at or after the deadline dead-letters the delivery with the reason (`held back longer than max-age: circuit open`) recorded as the step's error. No `delivery_attempt` row is written, because no request was made.
- The bulkhead's retry time is now also taken from the database clock read with the delivery, so every deferral uses one time base.
- The default for `max-age` is 24h, a starting point and not a measured value. It should be well above `circuit.open-cap`, so that a held delivery sees several probes before it is given up.

ADR 0012 still stands. This ADR adds the bound it was missing.

## Consequences

- Every delivery reaches a terminal state: DELIVERED, or DEAD_LETTERED after its attempts run out or after it has been held back for `max-age`. From the dead-letter queue it can be requeued, which restarts the clock.
- A dead-lettered delivery with no attempts can mean "held back too long". The reason is recorded on the engine step, not in the delivery log, which records only requests that were made.
- Deliveries whose deadline falls before their circuit's `open_until` wake at their own deadlines, not all at once with the circuit, which spreads the dead-lettering out.
- One more read column, and a check on each deferral. Deferral itself writes nothing extra.
- The deferral churn described in ADR 0012 is now bounded by `max-age`, not removed.

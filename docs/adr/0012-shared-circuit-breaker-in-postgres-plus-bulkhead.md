# 0012. Shared circuit breaker in PostgreSQL, plus a per-worker bulkhead

- Status: Accepted (2026-11-14)
- Date: 2026-11-12

## Context

A failing or hanging endpoint must not waste worker capacity or delay other endpoints (F-8, S-5, and the isolation target in requirements section 3). Several workers deliver to the same endpoint. See [design.md](../design.md), D10.

## Options considered

1. **Circuit state in one PostgreSQL row per endpoint, written by hand, plus an in-memory bulkhead per endpoint per worker.**
2. **An in-memory breaker per worker (e.g. Resilience4j)**: no database writes, but each worker discovers the failure separately (N times the failed calls and probes), state is lost on restart, and it adds a dependency.
3. **Redis**: out of scope.

## Decision

Option 1.

- `endpoint_circuit` holds `state` (CLOSED, OPEN, HALF_OPEN), `consecutive_failures`, `open_until` and `probe_token`.
- After N consecutive failures (timeout, connection error, 5xx, 429), the circuit opens until `open_until`. The open period doubles on each repeated opening, up to a cap.
- While open, deliveries Defer to `open_until` plus jitter, without counting an attempt.
- When `open_until` passes, exactly one worker wins the probe through a conditional `UPDATE ... WHERE state = 'OPEN' AND open_until <= now()`. Success closes the circuit, and failure reopens it for longer.
- Successes write only when `consecutive_failures > 0`, so a healthy endpoint's row is almost never written.
- The bulkhead caps in-flight requests per endpoint per worker. Excess deliveries Defer briefly.
- Circuit updates are applied in the delivery step's completion hook, so they are fenced with the result.

## Consequences

- Workers share one view of each endpoint, it survives restarts, and it can be exposed through metrics and the API.
- While a circuit is open, its deferred tasks are claimed and deferred again roughly once per open period. If load tests show that churn matters, the claim query gains a generic "gate key" filter (a new ADR).
- The bulkhead is per worker, so the total in-flight count per endpoint is at most the bulkhead size times the number of workers.

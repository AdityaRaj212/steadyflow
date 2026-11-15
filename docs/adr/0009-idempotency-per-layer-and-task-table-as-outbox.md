# 0009. Idempotency per layer, with the task table as the outbox

- Status: Accepted (2026-11-14)
- Date: 2026-11-12

## Context

Clients retry requests (S-10). Workers repeat steps (S-1, S-2). Acknowledgements get lost (S-8). An accepted event must never be lost, and a 2xx is returned only after commit (durability). Receivers deduplicate on a stable event ID (F-17). See [design.md](../design.md), D7 and section 6.2.

The outbox pattern solves "I changed my database and must also send a message; a crash between the two must not lose either". It writes the message into a table in the same transaction and has a relay send it afterwards.

## Options considered

1. **Unique keys at each layer, and the engine's own `task` table as the outbox**: one transaction covers the event and all its scheduled work.
2. **A separate outbox table and relay process**: only needed when the queue is another system, such as Kafka, which is a non-goal.
3. **Dual write** (commit the event, then enqueue separately): loses work if the process dies in between.

## Decision

Option 1:

| Layer | Protection |
|---|---|
| Ingest | Unique `(tenant_id, idempotency_key)`. A repeat with the same body returns the original event. A repeat with a different body returns 409, detected through `request_hash` |
| Workflow start | Unique `(workflow_type, idempotency_key)`. Delivery workflows use `delivery:<event_id>:<endpoint_id>` |
| State transitions | Fencing token (ADR 0004) |
| steadyflow's own writes | Completion hooks, which commit with the step result |
| Receiver | At-least-once delivery with a stable `webhook-id` (ADR 0010) |

Ingest writes the event, its deliveries, their workflow rows and their first tasks in one transaction, then returns 202.

## Consequences

- No relay process, and no window in which an event is stored but not scheduled.
- Fan-out size adds to ingest latency. If measurement shows it pushes ingest past target, fan-out moves to an asynchronous first task (a new ADR).
- Idempotency keys are remembered only for the retention window (ADR 0016), and this is documented in the API.

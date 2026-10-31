# Requirements

Status: draft for Phase 0 review. Not yet approved.

This document states what steadyflow must do and the properties it must have. It does not describe a design. Where a target value is not yet known it is marked **TBD** and listed under [Open questions](#open-questions); no numeric targets are asserted here.

## 1. Goal

A durable workflow engine whose state is stored in PostgreSQL, plus a multi-tenant webhook delivery service built on it. Work must not be lost when a process crashes, and one tenant's or endpoint's failures must not take down delivery for others.

## 2. Functional requirements

Priorities follow the scope in the README: Must / Should / Could.

### Must

| ID | Requirement |
|----|-------------|
| F-1 | Workflows and their state are persisted in PostgreSQL. |
| F-2 | Workers claim work using `SELECT ... FOR UPDATE SKIP LOCKED`, so concurrent workers do not claim the same item. |
| F-3 | A claim is a time-limited lease. Workers extend it with heartbeats. If a lease expires without a heartbeat, the work becomes claimable by another worker. |
| F-4 | Failed work is retried with backoff and jitter. |
| F-5 | Work that exhausts its retries moves to a dead-letter queue and can be inspected. |
| F-6 | Webhook deliveries are signed with HMAC so receivers can verify authenticity. |
| F-7 | Delivery supports multiple tenants, each with its own endpoints and signing secrets. |
| F-8 | Each destination endpoint has a circuit breaker so a failing endpoint is backed off from. |
| F-9 | Chaos tests exercise failure scenarios (see section 4). |
| F-10 | The README reports results only from scripts committed in this repository. |

### Should

| ID | Requirement |
|----|-------------|
| F-11 | Durable timers: scheduled work that survives restarts. |
| F-12 | Replay API: re-run a past workflow or delivery on request. |
| F-13 | k6 load tests. |

### Could

| ID | Requirement |
|----|-------------|
| F-14 | Sagas (compensating steps for multi-step workflows). |
| F-15 | Tenant fairness: one busy tenant cannot starve others. |

## 3. Non-functional requirements

Targets are TBD until Phase 0 is approved. Each category lists the concern, not a number.

- **Delivery semantics**: the delivery guarantee (expected: at-least-once, which implies receivers may see duplicates) must be stated explicitly and documented, including what identifier receivers can use to deduplicate. TBD, see Q-1.
- **Scale**: expected tenants, endpoints, throughput and payload size. TBD, see Q-2.
- **Latency**: acceptable delay between event creation and first delivery attempt. TBD, see Q-3.
- **Durability**: an accepted event or workflow step must not be lost if a worker or application process crashes. Whether this extends to database failure depends on the deployment and is TBD, see Q-4.
- **Availability and failure**: a slow or failing endpoint must not block delivery to other endpoints. A crashed worker must not leave work stuck indefinitely.
- **Security**:
  - Payloads are signed with HMAC using per-endpoint or per-tenant secrets (granularity TBD, see Q-5).
  - Secrets are not logged and are not stored in the repository.
  - Tenants cannot read or affect another tenant's data.
  - Outbound requests to tenant-supplied URLs raise server-side request forgery (SSRF) concerns; the policy is TBD, see Q-6.
- **Observability**: failures, retries, dead-lettering and circuit breaker state changes must be visible through logs and/or metrics. Specifics TBD.
- **Testability**: failure behavior is verified by automated tests, including the chaos tests in F-9.
- **Maintainability**: significant decisions are recorded as ADRs.

## 4. Failure scenarios and safety requirements

The system must be tested against these scenarios. "Expected behavior" is the requirement; how it is achieved is a design matter.

| ID | Scenario | Expected behavior |
|----|----------|-------------------|
| S-1 | A worker crashes while holding a claim. | The lease expires and another worker picks up the work. |
| S-2 | A worker stalls (alive but not heartbeating). | Same as S-1; the stalled worker's late result must not corrupt state (fencing approach TBD in design). |
| S-3 | Two workers attempt to claim the same item. | Exactly one succeeds. |
| S-4 | The destination endpoint returns errors or times out. | Retries with backoff and jitter; after the limit, dead-letter. |
| S-5 | An endpoint fails persistently. | The circuit breaker opens, avoiding wasted attempts and load on that endpoint, and recovers when the endpoint does. |
| S-6 | The application restarts mid-workflow. | Workflows resume from persisted state. |
| S-7 | The database connection is lost temporarily. | Work in flight is not silently dropped; behavior on recovery is defined in the design. |
| S-8 | A delivery succeeds but the acknowledgement is lost. | The delivery may be repeated; this is the at-least-once trade-off and must be documented. |
| S-9 | One tenant generates a large burst of events. | Other tenants are not blocked indefinitely (Must: no total starvation; strict fairness is Could F-15). |

## 5. Non-goals

- A user interface.
- A workflow definition language (DSL).
- Multi-region deployment.
- Kafka or other external message brokers.
- Kubernetes deployment.

## 6. Open questions

| ID | Question |
|----|----------|
| Q-1 | Is at-least-once delivery acceptable, with deduplication left to receivers? Is exactly-once explicitly out of scope? |
| Q-2 | What scale should the design target (tenants, endpoints, events per second, payload size)? Load tests should be sized from this. |
| Q-3 | What delivery latency is acceptable? |
| Q-4 | What failure of PostgreSQL itself must be tolerated (none, restart, failover)? |
| Q-5 | Are HMAC secrets per tenant or per endpoint? How are they rotated? |
| Q-6 | What is the policy for outbound URLs (scheme restrictions, private address ranges, redirects, response size and timeout limits)? |
| Q-7 | How do tenants authenticate to the service's API, and is authentication in scope for the first version? |
| Q-8 | What is a "workflow" in this project: a fixed set of step types, or code-defined steps run by workers? (Not a DSL, per non-goals.) |
| Q-9 | Is the webhook service a separate deployable from the workflow engine, or one application? |
| Q-10 | Build tool (Maven or Gradle), and local/CI environment for running PostgreSQL in tests. |

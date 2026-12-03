# Requirements

Status: approved (Phase 0, 2026-11-05), amended during Phase 1 review on 2026-11-12 (see [section 8](#8-change-log)). Answers to the open questions are recorded in [section 7](#7-open-questions).

This document states what steadyflow must do and the properties it must have. It does not describe a design. Numeric values in section 3 are **starting targets**: what we aim for, not measurements. They will be revised after the first measured load test, and any revision is recorded. Results are reported only from scripts in this repository.

## 1. Goal

A durable workflow engine whose state is stored in PostgreSQL, plus a multi-tenant webhook delivery service built on it. Work must not be lost when a process crashes, and one tenant's or endpoint's failures must not take down delivery for others.

## 2. Functional requirements

Priorities follow the scope in the README: Must / Should / Could. IDs are stable references. F-13 is split into F-13-i (Must) and F-13-ii (Should), and F-16 onward were added after the first draft, so the numbers are not in priority order.

### Must

| ID | Requirement |
|----|-------------|
| F-1 | Workflows and their state are persisted in PostgreSQL. |
| F-2 | Workers claim work using `SELECT ... FOR UPDATE SKIP LOCKED`, so concurrent workers do not claim the same item. |
| F-3 | A claim is a time-limited lease. Workers extend it with heartbeats. If a lease expires without a heartbeat, the work becomes claimable by another worker. |
| F-4 | Failed work is retried with backoff and jitter, and each retry’s due time is stored durably. |
| F-5 | Work that exhausts its retries moves to a dead-letter queue and can be inspected. |
| F-6 | Webhook deliveries are signed with HMAC so receivers can verify authenticity. |
| F-7 | Delivery supports multiple tenants, each with its own endpoints and signing secrets. |
| F-8 | Each destination endpoint has a circuit breaker so a failing endpoint is backed off from. |
| F-9 | Chaos tests exercise failure scenarios (see section 4). |
| F-10 | The README reports results only from scripts committed in this repository. |
| F-13-i | A k6 test measures sustained ingest and delivery latency against the section 3 targets. |
| F-16 | Event ingestion and workflow start accept a client-supplied idempotency key. A repeated request with the same key creates nothing new and returns the original result. Keys are remembered for the retention window (F-23). |
| F-17 | Every event has a stable event ID, sent with every delivery attempt and every replay, so receivers can deduplicate. |
| F-18 | Every delivery attempt is recorded in a delivery log (time, endpoint, attempt number, HTTP status or error, latency), queryable per event and per endpoint. |
| F-19 | Tenants authenticate to the API with API keys. A tenant can hold several keys and can create, list and revoke them; a key can have an expiry, and its last use is recorded. |
| F-20 | Workflows are defined in Java code as an ordered list of steps, each with a handler and a retry policy. |
| F-21 | Requests are rate limited: per tenant on event ingestion and on the management API, and per client address on failed authentication. A limited request gets HTTP 429 with a `Retry-After` header. Limits are configurable, with per-tenant overrides. |
| F-22 | An operator API, protected by an operator key supplied through configuration, creates and suspends tenants and issues a tenant's first API key. A suspended tenant's requests are rejected. |
| F-23 | A scheduled job deletes terminal workflow history, events, deliveries and attempts older than a configurable retention window. Dead-lettered work has its own, longer window. |

### Should

| ID | Requirement |
|----|-------------|
| F-11 | Workflows can schedule delayed steps that survive restarts. |
| F-12 | Replay API: re-run a past workflow or delivery on request. |
| F-13-ii | k6 scenarios cover noisy tenants, slow endpoints, and other advanced load patterns, including a run with about 1,000 mostly idle tenants. |

### Could

| ID | Requirement |
|----|-------------|
| F-14 | Tenant fairness: one busy tenant cannot starve others. |
| F-15 | Sagas (compensating steps for multi-step workflows). |
| F-24 | Self-service signup: a person creates a tenant with an email and password, and manages API keys after logging in. |

## 3. Non-functional requirements

Numbers below are starting targets (see the note at the top), sized for a single laptop running the whole system under Docker Compose.

- **Delivery semantics**: at-least-once. A receiver may see the same event more than once and deduplicates on the event ID (F-17). Exactly-once delivery to receivers is out of scope. Internal state transitions (steadyflow's own database writes) are applied exactly once, because each is a database transaction. Chaos tests report the number of duplicate deliveries and fail if any accepted event is lost. Every accepted event must end either acknowledged by the receiver or in the dead-letter queue. Retries of an event must reuse its event ID, and an idempotent test receiver must apply each event exactly once.
- **Scale**:
  - 10 to 50 tenants, hundreds of endpoints. This is sized for one laptop. What would change at thousands of tenants is described in the design, not built.
  - Sustained ingest of 200 events/s for 10 minutes. Load tests subscribe 2 endpoints to each event, so this is about 400 deliveries/s.
  - Maximum accepted payload 256 KB. Load tests use small payloads (about 1 KB) so the database fits on a laptop.
  - About 1 million delivery-attempt rows per load run.
- **Latency**:
  - p99 `POST /events` response time under 100 ms at the target ingest rate.
  - p95 time from event acceptance to first delivery attempt under 1 s, against a healthy test receiver.
  - Work held by a crashed worker is claimable again within one lease duration plus one poll interval. This is derived from configuration, so it can be checked exactly.
  - If delayed steps (F-11) are built, they fire no later than one poll interval plus small slack after their due time, at p99 under normal load.
- **Durability**: an accepted event or workflow step must not be lost if a worker or application process crashes. A request is acknowledged with 2xx only after it is committed to PostgreSQL. A PostgreSQL restart, including an unclean one, must not lose committed work (this relies on PostgreSQL's default durability settings, which must not be weakened). PostgreSQL failover and high availability are out of scope.
- **Availability and failure**: a slow or failing endpoint must not block delivery to other endpoints. A crashed worker must not leave work stuck indefinitely. Target: while one endpoint times out on every request, healthy endpoints' p95 delivery latency stays within 1.2× of baseline.
- **Tenant isolation under load**: a burst from one tenant must not block others indefinitely (Must, S-9). If tenant fairness (F-14) is built, the target is that while one tenant sends 10× the others' rate, a quiet tenant's p95 delivery latency stays within 2× of its solo baseline.
- **Security**:
  - Payloads are signed with HMAC-SHA256 over a timestamp and the body, using a per-endpoint secret. An endpoint may have two active secrets during rotation. The documented receiver check rejects timestamps more than 5 minutes old and compares signatures in constant time.
  - Secrets are not logged and are not stored in the repository. After creation, a secret is never returned in full.
  - Tenant API keys and the operator key are stored or compared as hashes, never in plaintext. A revoked or expired key is rejected immediately.
  - Rate limits (F-21) protect the service from one tenant's traffic and slow down repeated failed authentication.
  - Tenants cannot read or affect another tenant's data, and tests verify this.
  - Outbound requests to tenant-supplied URLs (server-side request forgery policy): only `http` and `https` URLs. By default, refuse loopback, private and link-local addresses, checked after DNS resolution, with an explicit allowlist for local development and tests. Do not follow redirects. Enforce connect and read timeouts and a cap on how much of a response body is read.
- **Observability**: failures, retries, dead-lettering and circuit breaker state changes must be visible through logs and metrics. Metrics (Micrometer) include at least: steps started, completed, failed and retried; dead-letter queue size; age of the oldest runnable item; lease expirations; timer lateness; delivery latency by outcome; circuit breaker state changes. Logs carry workflow, step and event IDs.
- **Testability**: failure behavior is verified by automated tests, including the chaos tests in F-9. Tests that involve the database run against real PostgreSQL (Testcontainers), not an in-memory substitute.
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
| S-7 | The database is temporarily unavailable (connection lost, or PostgreSQL restarted). | Work in flight is not silently dropped. The API returns errors instead of acknowledging work it could not persist. Workers reconnect with backoff and do not crash-loop. Further recovery behavior is defined in the design. |
| S-8 | A delivery succeeds but the acknowledgement is lost. | The delivery may be repeated; this is the at-least-once trade-off and must be documented. |
| S-9 | One tenant generates a large burst of events. | Other tenants are not blocked indefinitely (Must: no total starvation; strict fairness is Could F-14). |
| S-10 | A client retries a request with the same idempotency key. | Exactly one event or workflow is created (F-16). |
| S-11 | A step fails on every attempt (a "poison" item). | It is dead-lettered after its retry limit and does not delay other work. |
| S-12 | All workers are down for several minutes. | Accepted work and due retries, and timers if F-11 is built, wait durably and are processed when workers return. Timers fire late, but they fire. |
| S-13 | A tenant exceeds its rate limit. | Its excess requests get 429 with `Retry-After`; other tenants' requests are unaffected. |

### Invariants checked by chaos tests

After each scenario, an automated checker verifies:

1. Every accepted workflow reaches a terminal state (completed, compensated or dead-lettered) once the system is healthy again.
2. No step result is recorded twice, and no late write from a worker that lost its lease is accepted.
3. Every delivery attempt appears in the delivery log.
4. Duplicate deliveries are counted and reported (they are permitted under at-least-once).
5. If sagas (F-15) are built, compensations run only for completed steps, in reverse order.

## 5. Non-goals

- A user interface.
- A workflow definition language (DSL).
- Multi-region deployment.
- Kafka or other external message brokers.
- Kubernetes deployment.
- Exactly-once delivery to receivers (see delivery semantics in section 3).
- Ordering guarantees: deliveries to an endpoint may arrive in any order.
- User accounts, passwords, roles and OAuth, except self-service signup if Could F-24 is built.
- PostgreSQL failover or high availability.
- Workflow versioning, parallel or branching steps, and child workflows.
- Production TLS, external secrets management, and archiving data before retention deletes it.

## 6. Constraints

Fixed by the project owner. Changing one requires the owner's agreement and an ADR.

- Java 21, Spring Boot 4.x (changed from 3 on 2026-11-12, because 3.x no longer receives free patches; recorded in an ADR in Phase 2), Maven multi-module build with modules `engine-core`, `engine-worker`, `webhook-service`, `chaos`, `loadtest` and `deploy`.
- PostgreSQL is the single source of truth. Redis is used only if an ADR shows it is needed.
- Docker Compose for local runs, JUnit 6 (changed from 5 on 2026-11-13, because Spring Boot 4.1 manages JUnit 6; see ADR 0002) and Testcontainers for tests, k6 for load tests, Micrometer for metrics.
- Backend only.

## 7. Open questions

| ID | Question | Status |
|----|----------|--------|
| Q-1 | Is at-least-once delivery acceptable, with deduplication left to receivers? Is exactly-once explicitly out of scope? | Answered: yes to both. Receivers deduplicate on the event ID (F-17). |
| Q-2 | What scale should the design target (tenants, endpoints, events per second, payload size)? Load tests should be sized from this. | Answered: starting targets in section 3, revised after the first measured load test. |
| Q-3 | What delivery latency is acceptable? | Answered: starting targets in section 3. |
| Q-4 | What failure of PostgreSQL itself must be tolerated (none, restart, failover)? | Answered: restart, including unclean. Failover is out of scope. |
| Q-5 | Are HMAC secrets per tenant or per endpoint? How are they rotated? | Answered: per endpoint, with two active secrets during rotation. |
| Q-6 | What is the policy for outbound URLs (scheme restrictions, private address ranges, redirects, response size and timeout limits)? | Answered: the policy in section 3 (security). |
| Q-7 | How do tenants authenticate to the service's API, and is authentication in scope for the first version? | Answered: API keys with a lifecycle (F-19) and operator provisioning (F-22) are in scope. Self-service signup is Could (F-24). |
| Q-8 | What is a "workflow" in this project: a fixed set of step types, or code-defined steps run by workers? (Not a DSL, per non-goals.) | Answered: code-defined steps (F-20). |
| Q-9 | Is the webhook service a separate deployable from the workflow engine, or one application? | Deferred to Phase 1 (design). |
| Q-10 | Build tool (Maven or Gradle), and local/CI environment for running PostgreSQL in tests. | Answered: Maven; Testcontainers for PostgreSQL. Where load and chaos tests run is Q-11. |
| Q-11 | Where do load and chaos tests run (laptop, CI, cloud VM), and how are results kept comparable between runs? | Answered: all tests run on the development laptop under Docker Compose. Load runs use a fixed container CPU and memory budget, run k6 outside the containers, record machine, configuration and git commit with each result, and repeat each run to report median and spread. Results describe that machine only. |
| Q-12 | Where is rate-limit state kept (in memory per API instance, PostgreSQL, or another store)? | Answered: tenant limits in PostgreSQL so they stay correct with several API instances; the failed-authentication limit in memory. Redis was considered and deferred (ADR 0017). |

## 8. Change log

| Date | Change |
|------|--------|
| 2026-11-12 | Added F-21 (rate limiting), F-22 (operator provisioning), F-23 (retention) as Must, F-24 (self-service signup) as Could, and S-13. Extended F-16 and F-19. Retention moved out of the non-goals; user accounts stay out unless F-24 is built. Spring Boot constraint changed from 3 to 4.x. Load-test fan-out fixed at 2 endpoints per event. |
| 2026-11-12 | Q-12 answered. F-13-ii extended with a 1,000-tenant scenario. Phase 1 approved. |
| 2026-11-13 | Test constraint changed from JUnit 5 to JUnit 6 (ADR 0002). |
| 2026-11-14 | Phase 2 approved: ADRs 0002 to 0019 accepted. |
| 2026-11-15 | ADR 0020 approved |
| 2026-11-18 | ADR 0021 accepted: tenant names are unique ignoring case and surrounding spaces; a taken name gets 409 and creates nothing. |
| 2026-11-18 | ADR 0022 accepted: requeueing a dead-lettered step gives it a fresh `max-attempts` budget, and attempt numbers carry on, so earlier attempts stay in the history. |
| 2026-11-20 | ADR 0023 accepted: when the step execution timeout interrupts a handler, the handler's own result is recorded if it returns within `engine.interrupt-grace`, so the delivery log and status follow the engine's decision. |
| 2026-11-27 | The first load baseline (M6, README "Measured results") was measured. The section 3 targets are kept unchanged: two runs met all of them, and the run that missed the ingest target had a database stall of about 12 s, which is a different question from these targets. The baseline didn't measure the highest sustainable rate, so it gives no grounds to raise the 200 events/s target. Tightening the latency targets to the measured values would only restate the 100 ms poll interval. |
| 2026-11-21 | ADR 0024 accepted: a delivery held back by an open circuit or a full bulkhead for `delivery.max-age` (default 24h, from creation or the last requeue) is dead-lettered, so it reaches a terminal state as INV-1 requires. |
| 2026-11-23 | ADR 0025 accepted: signing-secret rotation. Q-5's "two active secrets during rotation" is extended to at most `secrets.max-active` (default 3), so a rotation retried after a lost response keeps the receiver's secret valid. |
| 2026-12-01 | The advanced load scenarios (M7, F-13-ii, README "Measured results") were measured. The isolation target (1.2× for healthy endpoints while one times out) was missed at 1.73×. The code was changed to meet it, not the target (ADR 0030), and it then measured 0.98×. The tenant-isolation target is unchanged: it applies once F-14 is built, which it isn't. |
| 2026-12-02 | ADR 0031 accepted: tenant fairness (F-14) splits each claim between the partitions with due work, then fills oldest first. The tenant-isolation target (quiet tenants within 2× while one sends 10×) is unchanged. It was met on the median at 10× (1.07×), but not in one run of three, where a stall of the whole stack also slowed ingest. With a 25× burst it measured 1.40×. |
| 2026-12-03 | Scope: sagas (F-15) are the last M8 item. Self-service signup (F-24) and encrypting signing secrets (ADR 0011) moved to future work, unscheduled. F-24 stays a Could requirement; it isn't dropped. |
| 2026-12-03 | ADR 0033 accepted: an exception thrown by a step handler is an attempt without a result, so when it ends the last attempt the engine calls `onAttemptsExhaustedWithoutResult`. A delivery whose last attempt throws is now dead-lettered with its run, so it shows in the dead-letter list that F-5 requires; before, it stayed `PENDING` or `RETRYING`. |
| 2026-12-03 | ADR 0032 accepted, and sagas (F-15) built: how compensations are declared, recorded and resumed. Invariant 5 now applies to the engine, and its tests check it (`SagaIT`). The delivery workflow has no compensation, so the chaos suite still doesn't exercise it. |

# Build plan

Status: approved (Phase 2, 2026-11-14).

This plan turns [requirements.md](requirements.md), [design.md](design.md) and the ADRs in [adr/](adr/) into milestones. They are ordered so that something runs end to end early: an event goes from the API to a test receiver at the end of M2, and later milestones harden that path. Every requirement ID appears in at least one milestone.

## How each milestone is run

This follows CLAUDE.md and the owner's working preferences:

1. Start with a five-line statement of what we're building and why.
2. Write tests first or alongside the code, never after.
3. Make small, focused changes. The owner reviews and commits; nothing is staged or committed by the assistant.
4. Explain the non-obvious code and its trade-offs.
5. Update `docs/learning-notes.md` with the concepts introduced.
6. Ask three interview-style questions and wait for answers before moving on.
7. Keep the README status line and roadmap current. Document a feature only once it exists.

If a design assumption breaks, stop, say so, and write a new ADR.

## Prerequisites (owner actions before M0)

All done as of 2026-11-14 (Temurin 21.0.13, colima with 4 CPUs and 8 GiB, Docker Compose 5.1.1, k6 2.4.0). The machine is an Apple M4 with 16 GB RAM.

| Item | State found | Needed |
|---|---|---|
| Free disk space | 67 GiB free (done) | Several GB for a JDK, Maven's dependency cache, Docker images and a PostgreSQL volume |
| JDK 21 | Only Java 8 registered. Homebrew has `openjdk@17`, which is too old | A JDK 21 build, for example Eclipse Temurin 21 (latest update at install time); `java -version` must report 21 |
| Docker runtime | Docker CLI and Compose plugin installed. The `colima` program is not installed (only a leftover Docker context), and no daemon is reachable | Install colima, then `colima start` with a fixed CPU and memory budget; `docker info` must succeed |
| k6 | Not installed | k6 2.x (v2.3.0 was the latest GitHub release when checked) |
| Maven | Not installed | Not needed globally: M0 adds the Maven Wrapper (see dependencies) |

## Dependencies requested for approval

Approving this plan approves these. Anything else is asked about separately.

| Dependency | Used for | ADR |
|---|---|---|
| `spring-boot-starter-parent` 4.1.x (4.1.2 at time of writing) | Build parent and managed versions | 0002 |
| `spring-boot-starter-webmvc` | REST API | 0002 |
| `spring-boot-starter-jdbc` | `JdbcClient`, HikariCP | 0014 |
| `spring-boot-starter-flyway`, `org.flywaydb:flyway-database-postgresql` | Migrations | 0014 |
| `org.postgresql:postgresql` | JDBC driver | 0014 |
| `spring-boot-starter-actuator` | Health and Micrometer metrics | design §9 |
| `spring-boot-starter-test` | JUnit, AssertJ, Mockito | 0002 |
| `spring-boot-testcontainers` | Connecting tests to containers | 0019 |
| `org.testcontainers:testcontainers-postgresql`, `testcontainers-junit-jupiter` | Integration and chaos tests | 0019 |
| Maven Wrapper (`mvnw`), pinned to Maven 3.9.16 | Reproducible builds without a global Maven | none: build tooling |

Maven 3.9.16 is the latest 3.9.x release. 3.10.0 is newer, but the long-established 3.9 line is the more conservative choice.

## Milestones

### M0. Build skeleton and local stack

**Tasks**
- Parent POM on Spring Boot 4.1.x with modules `engine-core`, `engine-worker`, `webhook-service`, `chaos`, `loadtest`, `deploy`. Add the Maven Wrapper.
- `deploy/`: Dockerfile for `webhook-service`, and `docker-compose.yml` with PostgreSQL 18 (pinned minor tag, checked to exist), one `api` container and two `worker` containers from the same image, selected by `steadyflow.roles` (ADR 0003).
- Schemas `engine` and `webhook`, each with its own Flyway history table and an initial empty migration (ADR 0014).
- Actuator health endpoint. Role switching in configuration.

**Acceptance criteria**
- `./mvnw verify` passes on a clean checkout.
- `docker compose up` starts all containers, and every role reports health UP.
- The README has a "Running locally" section.

**Test plan**
- An integration test starts PostgreSQL 18 with Testcontainers, runs both migrations in order, and loads the application context for each role.

### M1. Engine happy path

**Tasks**
- Engine tables: `workflow_run`, `step_run`, `task`, `step_attempt`, with indexes on `task (run_at)` and `task (partition_key, run_at)`.
- Workflow definition API and registry (F-20): steps, retry policy, execution timeout.
- `start(type, idempotencyKey, partitionKey, input)`, joining the caller's transaction (F-16 engine side, ADR 0009).
- Claim query (ADR 0004). Worker poll loop with idle back-off. Bounded virtual-thread executor (ADR 0015).
- Fenced completion. Next-step scheduling. Completion hooks.
- Java API to inspect a workflow's steps and attempts.

**Acceptance criteria**
- A three-step test workflow runs to `COMPLETED` with two workers in one test, and each step's output is visible to the next.

**Test plan**
- Unit: registry validation; mapping step results to actions.
- Integration:
  - Concurrent claimers over many tasks never claim the same task twice (S-3).
  - Starting the same workflow twice with one key creates one run (S-10, engine side).
  - A completion with a stale lease token changes nothing, and its completion hook is rolled back (S-2 core).

### M2. Webhook path end to end

**Tasks**
- Webhook tables: `tenant`, `api_key`, `endpoint`, `endpoint_secret` (with `secret_format`), `event`, `delivery`, `delivery_attempt`.
- Operator API: create a tenant and its first key (F-22). API-key filter (F-19, ADR 0008).
- Endpoint CRUD with `event_type` subscriptions (F-7).
- `POST /v1/events` (F-16):
  - idempotency key and request hash
  - 256 KB cap
  - event-type validation
  - fan-out in one transaction (ADR 0009)
- Delivery workflow and step (F-6, F-17):
  - JDK HttpClient with timeouts
  - Standard Webhooks signing (ADR 0010)
  - attempt row written before the call
- Delivery-log queries (F-18).
- Test receiver on the JDK's built-in HTTP server: verifies signatures, records requests, deduplicates on `webhook-id`, and can be told to fail or hang.

**Acceptance criteria**
- A script against `docker compose up`, using curl, takes an event end to end:
  1. The operator creates a tenant.
  2. The tenant registers an endpoint pointing at the test receiver.
  3. The tenant posts an event.
  4. The receiver logs a verified delivery.
  5. The delivery log shows the attempt.

**Test plan**
- Unit: signing against the spec's documented format; event-type validation; payload size limit.
- Integration:
  - Tenant A gets 404 for tenant B's endpoint.
  - Same idempotency key and body returns the same event ID; a different body returns 409.
  - Fan-out reaches only subscribed endpoints.
  - An event reaches the receiver with a valid signature.

### M3. Engine reliability

**Tasks**
- Batched heartbeats and handling of a lost lease.
- Per-step execution timeout.
- Retry policy with full jitter, and webhook response classification (ADR 0005).
- Defer, which counts no attempt and writes no attempt row.
- Dead-letter queue and requeue, in the engine and through `POST /v1/deliveries/{id}/requeue` (F-5).
- Graceful shutdown that returns unfinished tasks.
- Workers back off while the database is unavailable, and the API returns 503 (S-7).
- Check HikariCP for virtual-thread pinning under load (ADR 0015).

**Acceptance criteria**
- S-1, S-2, S-4, S-6 and S-11 are covered by passing integration tests.

**Test plan**
- Unit: backoff stays within bounds (seeded random source); classification table.
- Integration, with short leases:
  - An abandoned task is reclaimed after its lease expires (S-1).
  - A stalled worker's late result is rejected (S-2).
  - Retries end in dead-lettering (S-4).
  - A step that always crashes is dead-lettered (S-11).
  - Requeue resumes the workflow.
  - Shutdown returns tasks without counting an attempt (S-6).
  - The API returns 503 while PostgreSQL is stopped.

### M4. Protection and security

**Tasks**
- Shared circuit breaker with a single probe winner, plus the per-endpoint bulkhead (F-8, ADR 0012).
- Rate limiting (F-21, ADR 0017): PostgreSQL bucket for ingest and the management API; in-memory throttle for failed authentication per client address.
- Outbound URL policy (ADR 0018), plus the `InetAddressFilter` connection-time test.
- API-key lifecycle: list, revoke, expiry, `last_used_at` (F-19).
- Tenant suspension (F-22). Secret rotation with two signatures.

**Acceptance criteria**
- S-5 and S-13 are covered by passing tests.
- The README security section lists every control and every known limitation.

**Test plan**
- Unit:
  - Circuit state machine.
  - Address classifier (IPv4, IPv6, `fc00::/7`, `100.64.0.0/10`, link-local, loopback).
  - Token-bucket arithmetic with a fake clock.
- Integration:
  - With one endpoint failing, its circuit opens and a healthy endpoint is still delivered to (S-5).
  - When the probe is due, only one of several concurrent workers wins it.
  - 429 with `Retry-After` for a tenant over its limit while another tenant succeeds (S-13).
  - A revoked key gets 401. A suspended tenant gets 403.
  - During rotation the receiver accepts a signature from either secret.

### M5. Chaos suite and metrics

**Tasks**
- Spike: settle how faults are injected (the Testcontainers Docker client or the `docker` CLI, ADR 0019).
- Chaos harness: PostgreSQL, worker containers built from the application image, and the test receiver on one network.
- Invariant checker (requirements section 4) that also reports the duplicate count.
- Scenarios S-1, S-2, S-5, S-6, S-7, S-8 and S-12 (F-9).
- Micrometer metrics from design section 9. Query-based gauges refreshed periodically.

**Acceptance criteria**
- The whole chaos suite passes three consecutive local runs, and a script records each run's PASS/FAIL table and duplicate counts.

**Test plan**
- Each scenario is a JUnit test that injects its fault mid-run and then runs the invariant checker.
- A metrics test checks that each documented metric exists and changes when expected.

### M6. Retention and load baseline

**Tasks**
- Engine feature: start a workflow once per period (ADR 0016).
- Engine and webhook retention workflows, and the retention metric (F-23).
- k6 baseline (F-13-i): 200 events/s for 10 minutes, 2 endpoints per event.
- Run script that records machine, configuration and git commit. SQL queries for delivery latency.
- README "Measured results" section filled only from script output (F-10). Targets revised from results, with an ADR if a target changes.

**Acceptance criteria**
- The baseline is run 3 times, and the README reports the median and spread from those runs.
- Retention deletes only terminal rows older than their window.

**Test plan**
- Integration:
  - Several concurrent ticks create one retention workflow per period.
  - Retention leaves running work and recent rows untouched.
  - An idempotency key can be reused after its event has been deleted, which is the documented behaviour.

**All Must requirements are done after M6.**

### M7. Should items

- Delayed steps (F-11, ADR 0006). Small, because retries already use future `run_at`.
- Replay API (F-12): single delivery first, then range replay (first on the cut line).
- Advanced k6 scenarios (F-13-ii):
  - noisy tenant
  - slow endpoint (isolation target)
  - about 1,000 mostly idle tenants

### M8. Could items, in priority order

1. Tenant fairness (F-14, ADR 0013), starting with the `LATERAL` locking test.
2. Sagas (F-15, ADR 0007), shown with an example workflow in engine tests.

> **Changed in Phase 3 (2026-12-03).** Made sagas the last M8 item. The other two items moved to [Future work](#future-work), unscheduled.

### Future work

Not scheduled. Each starts only when the owner approves it.

- Encrypting signing secrets with AES-GCM (ADR 0011).
- Self-service signup (F-24). Needs its own design and ADR first: password hashing (a new dependency), sessions and email verification.

## Requirement coverage

| Milestone | Requirements | Scenarios |
|---|---|---|
| M0 | F-1 (schema groundwork) | none |
| M1 | F-1, F-2, F-3 (claim and lease), F-16 (engine), F-20 | S-3, S-10 (engine) |
| M2 | F-6, F-7, F-16, F-17, F-18, F-19 (basic), F-22 (create) | S-10 |
| M3 | F-3 (heartbeats), F-4, F-5 | S-1, S-2, S-4, S-6, S-7 (API), S-11 |
| M4 | F-8, F-19 (lifecycle), F-21, F-22 (suspend) | S-5, S-13 |
| M5 | F-9 | S-1, S-2, S-5 to S-8, S-12 |
| M6 | F-10, F-13-i, F-23 | none |
| M7 | F-11, F-12, F-13-ii | S-9 (measured) |
| M8 | F-14, F-15 | S-9 (fairness) |
| Future work | F-24 | none |

## Timeline

Working days of about 8 hours, following the per-milestone routine above (explanations, notes and a quiz each time).

| Day | Milestones |
|---|---|
| 1 | Prerequisites, M0, M1 |
| 2 | M2 |
| 3 | M3 |
| 4 | M4 |
| 5 | M5 |
| 6 | M6 |
| 7 | Buffer, M7 if time allows |

**Honest assessment.** Since the original 5 to 7 day estimate, the Must scope has grown: accounts and key lifecycle, rate limiting and retention were added. M0 to M6 are expected to fill six working days. The Should items (M7) may only partly fit in the seventh day, and the Could items (M8) are beyond the 7-day window. If we fall behind, the cut order is: range replay, then `Retry-After` handling, then advanced k6 scenarios. The chaos suite and the invariant checker are never cut.

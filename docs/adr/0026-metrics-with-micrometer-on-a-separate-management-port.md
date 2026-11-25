# 0026. Metrics with Micrometer on a separate management port

- Status: Accepted (2026-11-24)
- Date: 2026-11-24

## Context

Requirements section 4 (observability) and design.md section 9 ask for Micrometer metrics: tasks claimed, completed, retried, deferred and dead-lettered; lease expirations; the age of the oldest due task; the dead-letter queue's size; timer lateness; delivery latency by outcome; circuit breaker transitions; and rate-limit rejections. Spring Boot Actuator is an approved dependency and serves them. Four questions were open:

- **Where the engine's meters live.** Most engine events happen in `StepProcessor` (engine-core) and `Worker` (engine-worker), plain libraries with no Micrometer and no Spring Boot. Design.md section 3 already puts "engine metrics" in the worker runtime.
- **Where Actuator is served.** The API-key filter covers `/v1` and `/admin/v1` only. Until now Actuator served `/actuator/health` on the API port, 8080, without authentication, and the metrics would be served the same way.
- **When to count.** A result is recorded in a transaction that can roll back: the fence rejects a stale write, or the database goes away before the commit (S-2, S-7). A counter incremented inside that transaction counts things that never happened.
- **How to compute the gauges that need a query.** These are the oldest due task and the dead-lettered runs.

## Options considered

**Engine meters.**

1. **Declare `micrometer-core` in engine-core** (version managed by Spring Boot, already on the application's classpath through Actuator). Micrometer is a facade designed for libraries, as SLF4J is for logging. One class, `EngineMetrics`, names and registers every engine meter. engine-worker gets Micrometer through engine-core. Tests use Micrometer's `SimpleMeterRegistry`.
2. **An engine-owned listener interface** (for example `EngineMetrics` with a no-op default), implemented with Micrometer in webhook-service. The engine modules would get no new dependency. But the interface would have only one real implementation, and the adapter would only map one name onto another (CLAUDE.md: no abstractions for hypothetical needs).

**Actuator's port.**

1. **A separate management port, 8081** (`management.server.port`, configurable), serving health and metrics. The API port serves only the API. This is the usual production layout: the API port goes behind the load balancer, and the management port stays on the internal network.
2. **The API port, 8080.** Less change. But anyone who can reach the API can read the metrics, and keeping them private would need authentication in front of Actuator.

**Exposure format.**

1. **Actuator's JSON at `/actuator/metrics/{name}`**, with no further dependency.
2. **`micrometer-registry-prometheus`** for a Prometheus scrape endpoint. It is optional in design.md section 12 and not needed by any M5 acceptance criterion.

**When to count.**

1. **Only after the transaction that made it true has committed.** The engine counts after `TransactionTemplate.execute` returns. The circuit breaker, whose state changes inside the engine's transaction, counts in an after-commit synchronization.
2. **At the point of decision, inside the transaction.** Simpler, but it overcounts: during a database outage one result is retried several times before being abandoned, and each retry would count.

**Query-based gauges.**

1. **A periodic refresh**, `steadyflow.worker.gauge-refresh` (default 15s), with two short statements and NaN when a refresh fails.
2. **A query on each scrape.** The value is always fresh, but every scrape costs a query. A scrape during an outage would then wait on the pool's connection timeout (5 s), and many scrapers would mean many queries.

## Decision

- **Engine meters:** option 1. `micrometer-core` is declared in engine-core, and `EngineMetrics` holds every engine meter. The engine still knows nothing of the webhook service or of Spring Boot.
- **Port:** option 1. Actuator serves `health` and `metrics` on port 8081. Compose publishes it on 127.0.0.1 for the API container only, and the workers' management port is reachable only inside the Compose network.
- **Exposure:** JSON only. A Prometheus registry can be added later as its own decision.
- **Counting:** option 1, after commit. HTTP call durations are the exception: they are recorded when the call ends, because the call happened whether or not its result is recorded later.
- **Gauges:** option 1, refreshed periodically by every worker. Both gauges describe the whole system, so every worker reports the same value, and they must be aggregated with max, never sum.
- **Labels** are low-cardinality only: decision, lease-lost stage, outcome, circuit state, limit name. There is no tenant, endpoint or workflow label, because one series per tenant grows without bound. Those identifiers stay in the logs.
- **Names** follow design.md section 9, plus `steadyflow.tasks.lease_expired`. Design section 9 described `lease_lost` as covering "crash recoveries and fenced stale writes", but those are seen by different workers, so they get two meters:
  - `lease_expired` is counted by the worker that claims a task whose earlier lease ran out. The claim statement returns whether the task still had an owner, because every write that gives a task back clears the owner.
  - `lease_lost` (tag `stage`) is counted by the worker that finds its own lease gone.
- `steadyflow.timer.lateness` is recorded for every claim: how long the task had been due, by the database clock. Every task is a timer (design D4): a new task is due at once, a retry when its backoff ends, a deferred task when its deferral ends, and an abandoned task when its lease expires. Delayed steps (F-11) will be one more kind of the same thing.
- `steadyflow.retention.deleted` arrives with retention, in M6.

## Consequences

- Health moves to port 8081, so the Compose healthchecks, the Dockerfile, the chaos harness and the README change with it. Tests run the management server on a random port, as they do the API.
- The management port has no authentication. That is acceptable on the internal network and in Compose's loopback binding, but it must never be published to the internet. `application.yaml` says so.
- A counted result means a committed result. One case undercounts: a commit whose acknowledgement was lost (S-8). It committed, but the engine saw an error and retried the recording, which the fence then rejected. So that result is counted as a lost lease rather than as completed. The database remains the source of truth for exact numbers, and the chaos invariant checker reads the database, not the meters.
- Counters live in each process's memory and reset when it restarts, so a killed worker's counts are lost. A monitoring system scraping the counters treats a reset as a restart, which is how Micrometer counters are meant to be read.
- The dead-letter count scans `engine.workflow_run` without an index on status, every refresh interval in every worker. Retention (M6) keeps the table bounded, and the M6 load baseline will show whether that is enough before an index is added.
- engine-core now depends on `micrometer-core`. Anyone reusing the engine gets the facade and must pass `EngineMetrics` a registry. Micrometer's in-memory `SimpleMeterRegistry` is enough when nothing reads the meters.

# steadyflow

Durable workflow engine with a multi-tenant webhook delivery service (Java 21, Spring Boot, PostgreSQL).

<p align="center">
  <a href="docs/media/steadyflow-overview.mp4">
    <img src="docs/media/steadyflow-overview.jpg" alt="Watch the 24-second overview: the problem, how steadyflow solves it, and how to run it" width="820">
  </a>
  <br>
  <sub><b><a href="docs/media/steadyflow-overview.mp4">Watch the 24-second overview</a></b>: why webhook delivery fails, how steadyflow survives a crashed worker and a failing receiver, and the three steps to try it. The run shown is an illustration of the documented behaviour, not a recording. For a step-by-step version with the real rows and SQL, open <a href="docs/explainer.html">Inside steadyflow</a>.</sub>
</p>

> **New to steadyflow? Start here.**
> 1. **Watch the overview** above for the big picture (24 seconds).
> 2. **Step through [Inside steadyflow](docs/explainer.html)**, an interactive walk through seven scenarios: a delivery, a worker crash, a frozen worker, retries and the dead letter, the circuit breaker, a saga and tenant fairness. Each step shows the real table rows, lease tokens and SQL, and names the ADRs and classes behind it. GitHub shows HTML files as source, so download the file and open it in a browser. It is a scripted model and doesn't connect to a running system.
> 3. **Run it yourself** with [Running locally](#running-locally).

**Status: complete. Every Must, Should and Could requirement is built except self-service signup, which is future work along with encrypted signing secrets. Phases 0 to 3 are done (milestones M0 to M8, see [Roadmap](#roadmap)). On the final code (commit 73123aa) the full chaos suite (S-1, S-2, S-5, S-6, S-7, S-8 and S-12, plus the invariant checker's self-test) passed 3 of 3 consecutive runs, recorded by `chaos/run-suite.sh` in `chaos/results/20261203T143343Z/summary.md`. The load tests' numbers, measured on one laptop, are under [Measured results](#measured-results). This is a portfolio project: it is not production-ready, and the gaps are listed under [Security](#security) and in the requirements' non-goals.**

What it does:
- **Build and deployment.** The Maven multi-module build. One application image that runs as an API or a worker process. A Docker Compose stack with health checks and a test receiver.
- **Engine.** Workflows defined in Java as ordered steps, idempotent start, `SKIP LOCKED` claiming with leases and fencing tokens, fenced completion with completion hooks, and a worker runtime on virtual threads. Reliability (M3):
  - batched heartbeats, which also interrupt a step early once its lease is lost;
  - a per-step execution timeout, after which the handler gets a short grace to report its own result (ADR 0023);
  - a callback that tells the handler when the engine gives up without a result from it, whether its workers crashed, its last attempt timed out, or it threw (ADR 0023, ADR 0033). So a delivery is dead-lettered along with its run;
  - retries with capped exponential backoff and full jitter;
  - Defer, which runs a step later without counting an attempt;
  - a dead-letter queue with requeue;
  - dead-lettering of a step whose worker dies on every attempt;
  - graceful shutdown that returns unfinished tasks uncounted;
  - result recording that is retried through a database outage until the lease runs out.
- **Webhook service:**
  - an operator API that creates tenants and their first API key, suspends and reactivates tenants, and issues a new key to a tenant that has none left;
  - API-key authentication (only SHA-256 hashes are stored), and key management by each tenant: several keys at once, an optional expiry, revocation that takes effect on the next request, and `last_used_at`, written at most once per `api-keys.last-used-interval` (default 1m) per key;
  - endpoint CRUD with event-type subscriptions;
  - an outbound URL policy against server-side request forgery (ADR 0018): an endpoint's host is resolved, and any loopback, private, link-local, IPv6 unique-local, carrier-grade NAT, multicast or unspecified address is refused, both when the endpoint is saved (400) and again before each send (the delivery is dead-lettered without a request). Redirects are never followed. `outbound.allowlist` exempts address ranges or hostnames, for development and tests only;
  - `POST /v1/events` with idempotency keys, a 256 KB cap, and fan-out in the same transaction as the event;
  - delivery signed with the [Standard Webhooks](https://www.standardwebhooks.com/) scheme, and signing-secret rotation: older secrets stay valid for a grace period (default 24h, or 0 for a leaked secret) and every request carries one signature per active secret (ADR 0025);
  - a delivery log of every attempt, requeue of a dead-lettered delivery, and replay of a finished one (M7, ADR 0028): a new delivery of the same event, so the receiver gets the same `webhook-id` again;
  - range replay of an endpoint's dead-lettered (or delivered) deliveries in a time window (M7, ADR 0029), run in the background in batches of `replay.batch-size` (default 100) with `replay.batch-pause` (default 1s) between full batches. For each event it looks at the endpoint's latest delivery, so replaying the same window again doesn't send an event twice;
  - a circuit breaker per endpoint, shared by all workers through PostgreSQL. After `circuit.failure-threshold` consecutive timeouts, connection errors, 5xx or 429 responses it holds that endpoint's deliveries back without spending attempts, then lets exactly one worker probe it, opening for twice as long after each failed probe (ADR 0012). Held deliveries come back at random times spread over the next open period, so they don't all come due at once (ADR 0030);
  - a bulkhead that caps in-flight requests per endpoint per worker, so a hanging endpoint can't take every worker slot before its circuit opens;
  - rate limits (ADR 0017), as token buckets: per tenant on ingest and, separately, on the rest of the tenant API, kept in PostgreSQL so they hold across API instances; and per client address on failed authentication, in memory, checked before any key is looked up. Limited requests get 429 with `Retry-After`. The operator can override a tenant's limits;
  - a maximum age for held deliveries: one held back by an open circuit or a full bulkhead for `delivery.max-age` (default 24h, counted from creation or the last requeue) is dead-lettered instead of deferred again, so it can be seen and requeued (ADR 0024);
  - 503, never an acknowledgement, while PostgreSQL is unavailable.
- **Chaos suite (M5).** JUnit tests that start PostgreSQL, the test receiver, an API container and worker containers built from this checkout, inject a fault through Docker, and then run an invariant checker against the database and the receiver's records. It prints PASS or FAIL for each invariant in requirements section 4, plus the number of duplicate deliveries, which at-least-once delivery permits. It covers:
  - the checker, with a test that breaks the database one way at a time and expects the matching invariant to fail;
  - S-1: a worker is killed with SIGKILL in the middle of deliveries, and the other worker takes its work over once the leases expire.
  - S-2: a worker is frozen with `docker pause` past its lease while holding deliveries. The other worker takes them over, and when the frozen worker wakes, none of its late results is recorded; it then goes on working normally.
  - S-5: one endpoint hangs on every request while four others stay healthy. No worker ever has more requests open to it than the bulkhead allows, its circuit opens and defers its deliveries, and no healthy delivery waits as long as one request timeout. When the endpoint recovers, its deferred deliveries go out.
  - S-6: the API and both workers get SIGTERM together, then PostgreSQL is stopped, and everything is started again. Each container exits by itself within Docker's deadline, the workers hand their unfinished tasks back instead of leaving them to expire, and nothing accepted is lost.
  - S-7: PostgreSQL is stopped cleanly, and later killed with SIGKILL, for 10 s each while events keep arriving. The API answers 503 (or 202 for what it committed), the worker processes keep running without a restart, and every invariant holds once the database is back.
  - S-8: the receiver applies deliveries but answers after the sender's timeout, so the acknowledgement is lost. Each such delivery is sent again with the same `webhook-id`, and the receiver counts exactly one duplicate per timed-out attempt.
  - S-12: both workers are killed for a minute while the API keeps accepting events and scheduled retries come due. Nothing runs meanwhile; when the workers return, every queued task runs.
  - `chaos/run-suite.sh`, which runs the whole suite several times in a row and writes each run's PASS/FAIL table and duplicate counts to `chaos/results/`.
- **Metrics (M5, ADR 0026).** Micrometer meters, served by Actuator as JSON on the management port (8081), never on the API port:
  - engine: tasks claimed, completed, retried, deferred and dead-lettered; steps that started a saga's compensation and compensations completed (`compensating`, `compensated`, M8); claims that took over an expired lease (`lease_expired`); a worker finding its own lease gone (`lease_lost`, by stage); how overdue each task was when claimed (`timer.lateness`); tasks per claim statement, by pass (`claim.size`, tag `pass`: `fair` or `fill`, M8); and two gauges refreshed by query every 15 s, the oldest due task's age and the number of dead-lettered runs;
  - webhook service: the duration of each outbound call, by outcome (`success`, `http_error`, `timeout`, `network_error`, `interrupted`); circuit transitions, by from and to state; and requests refused by each rate limit.

  Results are counted only once their transaction has committed. There are no per-tenant or per-endpoint tags, so the number of series stays fixed; the logs carry those IDs. Retention adds `steadyflow.retention.deleted`, rows deleted by table.
- **Retention (M6, ADR 0016 and ADR 0027).** Each worker starts one clean-up run per `retention.interval` (default 1h). The period is the idempotency key, so one run happens per period however many workers there are. It is an ordinary engine workflow, with leases, retries and crash recovery. It deletes:
  - completed runs, and events whose deliveries were all delivered, after `retention.completed` (default 7d);
  - dead-lettered work after `retention.dead-lettered` (default 30d), so there is time to requeue it;
  - signing secrets that expired more than `retention.completed` ago.

  It never deletes running work or anything inside its window. Each step execution deletes one batch of `retention.batch-size` rows (default 1000) in one short transaction, then defers itself while there is more. A delivery being requeued while the clean-up looks at it is kept.
- **Delayed steps (M7, F-11, ADR 0006).** A step can declare a delay with `StepDefinition.withDelay(...)`. When it is scheduled, after the previous step completes or, for the first step, when the workflow starts, its task gets `run_at = now() + delay` by the database clock, in the same transaction. There is no separate timer store: a delayed step is claimed, leased, fenced and recovered like any other task, so it survives restarts and fires late, not never, if every worker is down. The delay applies once: a retry waits for its backoff, and a requeue runs at once. While workers are idle they poll at most every `worker.poll-interval-max` (default 2s), which bounds how late a timer fires; `steadyflow.timer.lateness` records how long each task had been due when it was claimed. The webhook delivery workflow has no delayed steps.
- **Tenant fairness (M8, F-14, ADR 0031).** A worker's claim splits its free slots evenly between the partitions that have a due task (the tenant, for webhook deliveries), in rotation, then gives any slots left to the oldest due tasks. So a quiet tenant gets a share of the next claim whatever another tenant's backlog, and a lone busy tenant still gets every slot. It needs no extra table: a recursive query skips along the existing `(partition_key, run_at)` index, one entry per partition with a task, so tenants without tasks cost nothing. Within a tenant the order stays oldest first. Each worker keeps its own rotation cursor in memory, so fairness is per worker and per claim, not a quota. A full worker now waits for a free slot and claims at once, instead of backing off as if idle, which it did before M8 (ADR 0031, Context item 8).
- **Sagas (M8, F-15, ADR 0007 and ADR 0032).** A step can declare an undo with `StepDefinition.withCompensation(...)`, with its own retry policy and timeout. When a step fails permanently (`Fail`, retries used up, or attempts used up without a result), the engine undoes the earlier completed steps that have an undo, newest first, one at a time, then marks the run `COMPENSATED`. The failed step isn't undone, and steps without an undo are skipped. If nothing before the failed step has an undo, the run is dead-lettered as before. Undos are ordinary tasks, with the same claim, lease, fencing token and retries as steps, and each one gets its own step's output and an idempotency key of its own. A failed undo dead-letters the run half undone, and requeue resumes undoing at that step. The webhook delivery workflow has no undo, so sagas are shown with a trip-booking workflow in the engine's tests (`SagaIT`).
- **Load baseline (M6).** `loadtest/run.sh` runs the k6 baseline (`loadtest/baseline.js`) against its own throwaway copy of the Compose stack, measures delivery latency from database timestamps (`loadtest/results.sql`), and writes each run, with the median and spread, to `loadtest/results/`. `loadtest/watch.sh` shows a live view during a run. Results are under [Measured results](#measured-results).

Of the scope below, only self-service signup (a Could item) isn't built; it is future work, with encrypted signing secrets (see [Roadmap](#roadmap)).

Security controls and their known limitations are listed under [Security](#security).

**Known limitation (circuit breaker).** While an endpoint's circuit is open, each deferred delivery is claimed and deferred again about once per open period (at most `circuit.open-cap`), until it is delivered or reaches `delivery.max-age`. That is wasted claim work if one dead endpoint has a large backlog (ADR 0012, Consequences). Because held deliveries are spread over the open period, an endpoint that recovers gets its backlog over up to one open period, not at once, and newer deliveries can overtake older ones (ADR 0030). A delivery dead-lettered for its age has no attempts in the delivery log, because no request was made; the reason is recorded on its engine step.

## Goal

Build a workflow engine whose state lives in PostgreSQL, so that work survives process crashes, and use it to power a webhook delivery service that serves multiple tenants reliably. The project is also an exercise in designing, testing and documenting a failure-tolerant system, with each significant decision recorded in an ADR.

## Scope

### Must

- Postgres-backed workflows
- Lease-based worker claiming (`SKIP LOCKED`, leases and heartbeats)
- Retries with backoff and jitter
- Dead-letter queue
- HMAC-signed webhook delivery
- Per-endpoint circuit breaker
- Chaos tests
- A k6 load test for sustained ingest and delivery latency
- Idempotency keys on event ingestion and workflow start
- A stable event ID on every delivery, so receivers can deduplicate
- Delivery log of every attempt
- API key authentication with key lifecycle (create, list, revoke, expiry)
- Operator API to create and suspend tenants
- Per-tenant rate limiting
- Scheduled retention clean-up of old history
- Workflows defined in Java code as ordered steps
- A README with measured results (only numbers produced by scripts in this repo)

### Should

- Delayed steps that survive restarts (durable timers)
- Replay API
- Advanced k6 scenarios (noisy tenants, slow endpoints)

### Could

- Tenant fairness
- Sagas
- Self-service signup (not built: future work)

## Non-goals

- UI
- Workflow DSL
- Multi-region deployment
- Kafka
- Kubernetes

## Stack

- Java 21
- Spring Boot 4.x, Maven multi-module build
- PostgreSQL
- Docker Compose (local runs)
- JUnit 6 and Testcontainers (tests)
- k6 (load tests)
- Micrometer (metrics)

The stack may be refined by ADRs in [docs/adr/](docs/adr/). Further dependencies are added only after discussion and, where significant, an ADR.

## Running locally

You need JDK 21 and a Docker engine (this project is developed with colima on macOS). Maven is not needed: the Maven Wrapper (`./mvnw`) downloads Maven 3.9.16 and checks its SHA-256.

Build and run all tests (integration tests start PostgreSQL 18.7 with Testcontainers):

```sh
./mvnw verify
```

Start the stack (PostgreSQL, one API container, two worker containers and the test receiver):

```sh
cd deploy
cp .env.example .env        # .env is ignored by git
# In .env: set a local-only POSTGRES_PASSWORD, and OPERATOR_KEY_HASH as .env.example explains.
docker compose up --build -d
docker compose ps           # all five containers should become "healthy"
curl http://127.0.0.1:8081/actuator/health   # health and metrics are on the management port, 8081
docker compose down         # add -v to also delete the database volume
```

Take one event end to end (M2's acceptance test). The script prints ids only, never keys or secrets:

```sh
export OPERATOR_KEY=<the key whose SHA-256 you put in .env>
deploy/e2e-smoke.sh         # needs curl and jq; ends with "PASS: event ... delivered, verified and logged"
```

Run the chaos suite (M5). It builds the application and test-receiver images with `docker build` (tagged `:chaos`), starts its own containers, and writes one report per scenario, with every container's log, to `chaos/target/chaos-reports/`. Short leases and retries keep most scenarios to about a minute; S-12 keeps the workers down for a full minute on top of that:

```sh
./mvnw -pl chaos verify -Pchaos
```

M5's acceptance is three green runs in a row. `chaos/run-suite.sh [runs]` (default 3) runs the suite that many times, each a clean build, and writes a summary with each run's PASS/FAIL table, duplicate counts, commit and machine to `chaos/results/<UTC time>/summary.md`, next to each run's reports and logs. It exits non-zero unless every run passed.

Read a metric. The API container's management port is published on the host's loopback; the workers' is reachable only inside the Compose network:

```sh
curl -s http://127.0.0.1:8081/actuator/metrics                                   # every meter name
curl -s 'http://127.0.0.1:8081/actuator/metrics/steadyflow.ratelimit.rejected?tag=limit:ingest'
docker compose exec worker curl -s localhost:8081/actuator/metrics/steadyflow.queue.oldest_due_age
```

Watch M3's reliability behaviour happen, with a live view of the database. In one terminal, run
`deploy/demo/watch.sh`. In another, run `deploy/demo/m3.sh` (crash, zombie, shutdown, retries, requeue,
timeout and database outage). See [deploy/demo/README.md](deploy/demo/README.md).

### The API in brief

Every route sends `Authorization: Bearer <key>`. JSON fields are snake_case.

| Route | Key | Purpose |
|---|---|---|
| `POST /admin/v1/tenants`, `GET /admin/v1/tenants` | operator | Create a tenant (returns its first API key, once) and list tenants. Names are unique ignoring case, and a taken name returns 409 |
| `PATCH /admin/v1/tenants/{id}` | operator | Suspend (`{"status": "SUSPENDED"}`) or reactivate (`"ACTIVE"`) a tenant, from its next request on |
| `POST /admin/v1/tenants/{id}/api-keys` | operator | Issue a tenant a new key, for one that revoked or let expire all of its own. Optional body `{"expires_at": "..."}` |
| `GET /admin/v1/tenants/{id}/rate-limits`, `PUT/DELETE /admin/v1/tenants/{id}/rate-limits/{limit}` | operator | A tenant's effective `ingest` and `management` limits, and setting (`{"rate": 0.5, "burst": 10}`, rate in requests per second) or removing its override |
| `POST /v1/api-keys`, `GET /v1/api-keys`, `DELETE /v1/api-keys/{id}` | tenant | Create a key (optional body `{"expires_at": "2027-01-01T00:00:00Z"}`, which must be in the future; the full key is returned once), list keys with their status (`ACTIVE`, `REVOKED`, `EXPIRED`) and times but never a secret, and revoke one. Any key may be revoked, including the one in use and the last one |
| `POST /v1/endpoints`, `GET /v1/endpoints`, `GET/PATCH/DELETE /v1/endpoints/{id}` | tenant | Endpoint CRUD. `event_types` lists the subscribed types, or `["*"]` for all. Creating an endpoint returns its `whsec_...` signing secret, once |
| `POST /v1/endpoints/{id}/secrets/rotate` | tenant | A new signing secret, returned once. Older secrets stay valid for `grace_seconds` (optional body, default and maximum `secrets.rotation-grace`, 24h; 0 ends them now). Returns every active secret's id and expiry, never their values. 409 if the endpoint would have more than `secrets.max-active` (3) active secrets |
| `POST /v1/events` | tenant | Ingest. Headers: `Idempotency-Key` (required) and `Event-Type` (such as `invoice.paid`). The body is any JSON document up to 256 KB, delivered byte for byte. Returns 202 with `event_id`. Repeating the same key and body returns the same event; the same key with a different body or type returns 409. A key is remembered only while its event is kept: once retention deletes the event, the same key creates a new event |
| `GET /v1/events/{id}`, `GET /v1/events/{id}/deliveries` | tenant | An event and its deliveries' statuses |
| `GET /v1/deliveries?endpoint_id=&status=&from=&to=&limit=` | tenant | Search deliveries (`status`: `PENDING`, `RETRYING`, `DELIVERED`, `DEAD_LETTERED`) |
| `GET /v1/deliveries/{id}`, `GET /v1/deliveries/{id}/attempts` | tenant | One delivery and its attempt log: HTTP status or error, duration, and the start of the response body |
| `POST /v1/deliveries/{id}/requeue` | tenant | Requeue a `DEAD_LETTERED` delivery. Returns 202 with the delivery back in `PENDING`, and 409 for any other status, or if retention is removing it. It gets `max-attempts` new attempts, and attempt numbers carry on (ADR 0022) |
| `POST /v1/deliveries/{id}/replay` | tenant | Replay a `DELIVERED` or `DEAD_LETTERED` delivery (ADR 0028). Header: `Idempotency-Key` (required). Returns 202 with a new `PENDING` delivery of the same event to the same endpoint, with `replay_of` set to the delivery replayed, its own attempts and its own max-age. It goes to the endpoint's current URL, signed with its current secrets. Repeating the same key returns the same replay. 409 if the delivery is still in flight, its endpoint is disabled or deleted, or retention removed it. Every delivery in a response carries `replay_of`, null for an original |
| `POST /v1/endpoints/{id}/replay` | tenant | Replay the endpoint's deliveries in a window (ADR 0029). Header: `Idempotency-Key` (required). Body `{"from": "...", "to": "...", "status": "DEAD_LETTERED"}`: `from` and `to` are required, and `status` is `DEAD_LETTERED` (the default) or `DELIVERED`. For each event first delivered to the endpoint in `[from, to)`, and before the request, the endpoint's latest delivery of that event is replayed if it has that status. Returns 202 with the job, `RUNNING`. Repeating the same key and body returns the same job; the same key with a different body returns 409. 404 for an unknown or deleted endpoint, 409 for a disabled one |
| `GET /v1/endpoints/{id}/replays/{replay id}` | tenant | A range replay's progress: `state` (`RUNNING`, `COMPLETED` or `FAILED`), `replayed`, and `skipped` (deliveries that changed after they were picked: requeued, replayed by someone else, removed by retention, or their endpoint was disabled) |

Another tenant's resources return 404. A missing, unknown, wrong, revoked or expired key gets 401, and a suspended tenant gets 403. A tenant over its limit gets 429 with `Retry-After` in seconds: `POST /v1/events` spends the `ingest` limit, every other `/v1` route the `management` limit. A client address with too many recent failed authentications gets 429 on every `/v1` and `/admin/v1` route until it cools down. Behind a reverse proxy, set `server.forward-headers-strategy=native` and `server.tomcat.remoteip.internal-proxies` to the proxy's address, so the client address comes from `X-Forwarded-For`; by default the header is ignored, so it can't be spoofed. While PostgreSQL is unreachable, every route that needs it, authentication included, returns 503 and acknowledges nothing. Ingest is idempotent, so retrying with the same `Idempotency-Key` is safe.

In the attempt log, `finished: false` means the outcome is unknown: the attempt is in flight, or its worker died or gave it back on shutdown. An attempt given back on shutdown doesn't count against `max-attempts`, so the next attempt reuses its number. Both rows stay, because the first request may have reached the receiver.

**What receivers get.** Each delivery is a `POST` with the tenant's exact bytes and three headers, following Standard Webhooks:
- `webhook-id`: the event id, the same on every retry, so receivers can deduplicate.
- `webhook-timestamp`: Unix seconds.
- `webhook-signature`: `v1,<base64 HMAC-SHA256 of "id.timestamp.body">`, keyed with the base64-decoded part of the `whsec_` secret. During a rotation it holds one such entry per active secret, space-separated, newest first; accept the request if any of them verifies.

Receivers should reject timestamps more than 5 minutes from their clock and compare signatures in constant time. Delivery is at-least-once. Any non-2xx response, timeout or connection error is retried with the same `webhook-id` until attempts run out, and redirects are never followed. After attempt n fails, the next one waits a random time between 0 and `base × 2^(n-1)`, capped at `cap` (the `steadyflow.engine.retry.*` settings).

**Using colima.** Testcontainers does not read Docker contexts, so it needs two settings:

```sh
# ~/.testcontainers.properties
docker.host=unix\:///Users/<you>/.colima/default/docker.sock
```

```sh
# shell profile, for example ~/.zshrc. Ryuk, the Testcontainers clean-up container,
# mounts the socket path as seen inside the colima VM.
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
```

Homebrew's `docker-compose` and `docker-buildx` plugins also need `"cliPluginsExtraDirs": ["/opt/homebrew/lib/docker/cli-plugins"]` in `~/.docker/config.json`.

## Measured results

Only numbers produced by scripts in this repository are reported here, and each describes one machine.

### Load baseline (F-13-i)

`loadtest/run.sh 3`, run on 2026-11-27. The script's own summary is in `loadtest/results/20261127T172649Z/summary.md`, next to each run's raw numbers.

- **Machine:** the development laptop, Apple M4 (10 cores, 16 GB). Docker runs in a colima VM with 4 CPUs and 7.7 GiB, shared by every container; containers have no limits of their own. k6 2.4.0 runs on the host and reaches the API through colima's port forwarding.
- **Stack:** `deploy/docker-compose.yml` with `application.yaml`'s defaults: PostgreSQL 18.7, 1 API and 2 worker containers, and the test receiver. Each run starts from an empty database.
- **Load:** 30 s of warm-up (not reported), then 200 events/s for 10 minutes, round robin over 10 tenants. Each event goes to 2 endpoints, so that's 400 deliveries/s, with payloads of about 1 KB.
- **Code:** commit 3e54a9d (retention), plus this slice's changes, not yet committed: the test-receiver fix and the Compose variables.

| Metric | Median | Spread over 3 runs | Target |
|---|---|---|---|
| Events accepted per second | 200 | 196.2 to 200 | 200, sustained |
| `POST /v1/events` p50 | 1.5 ms | 1.5 to 1.5 ms | |
| `POST /v1/events` p95 | 4.8 ms | 4.7 to 5.6 ms | |
| `POST /v1/events` p99 | 14.0 ms | 12.1 to 725.9 ms | under 100 ms |
| Accepted to first delivery attempt, p50 | 49.4 ms | 46.6 to 51.2 ms | |
| Accepted to first delivery attempt, p95 | 99.6 ms | 98.5 to 103.0 ms | under 1 s |
| Accepted to first delivery attempt, p99 | 109.8 ms | 109.6 to 349.0 ms | |
| Accepted to delivered, p95 | 105.9 ms | 105.1 to 107.6 ms | |
| First attempts per second | 400 | 392.4 to 400 | |

Ingest latency is k6's response time for `POST /v1/events`, as seen from the host. Delivery latency comes from database timestamps: event accepted, first attempt started (written just before the HTTP call), delivery recorded. So only one clock is involved.

**Across all three runs,** every accepted event was delivered to both endpoints: 240,002, 235,444 and 239,994 deliveries. None was dead-lettered and none needed a second attempt. When k6 stopped, nothing was left to deliver.

**What the runs show:**

- **Runs 1 and 3 met every target.** Run 3 dropped 4 iterations, meaning k6 skipped 4 of its scheduled requests. It recorded no errors anywhere, and k6 reports only the number, so their cause isn't known.
- **Run 2 stalled for about 12 seconds.** From 17:47:38 to about 17:47:50 UTC, the workers' and the API's throughput fell to almost nothing. All three processes then reported that no database connection came within the pool's 5 s timeout. As a result:
  - 186 requests were answered 503, not 202, so nothing was acknowledged without being stored;
  - k6 dropped 2,093 iterations once all 300 of its virtual users were waiting;
  - its p99 rose to 725.9 ms.

  PostgreSQL logged no error and didn't restart. Checkpoints ran in every run, with syncs of 0.1 s or less, so they don't explain it. The stall began in the same second that macOS logged the display turning back on after nearly 5 minutes off. That is a coincidence in time, not a proven cause.
- **Delivery latency comes from polling, not from a lack of capacity.** This is an inference, not a measurement: the poll interval wasn't varied to test it. After a claim finds no work, a worker sleeps `worker.poll-interval-min` (100 ms) before claiming again. A wait of up to 100 ms fits a p50 of about 50 ms and a p95 of about 100 ms. It also fits the queue samples: the most due tasks ever seen was 38 to 40, which is about 100 ms of arrivals at 400 per second.
- **Not measured:**
  - the highest rate the stack can sustain, since only 200 events/s was run;
  - a slow endpoint or a noisy tenant (F-13-ii, measured below);
  - any other machine.

The targets in the requirements are unchanged (see its change log).

### Advanced scenarios (F-13-ii)

`loadtest/run.sh <scenario> 3`, run on 2026-12-01 on the same machine and stack as the baseline. Each scenario's script summary is in its own directory under `loadtest/results/`, named below.

- **Phases:** each run has 30 s of warm-up (not reported), then three phases back to back in the same stack: **control**, **test** (the disturbance) and **after**. Ratios compare phases within one run, so anything that makes a run's stack faster or slower affects both sides of the ratio.
- **Load:** 10 tenants share 200 events/s in every phase, with 2 endpoints each and payloads of about 1 KB. Latency is accepted to first attempt, from database timestamps, as in the baseline.
- **Code:** commit 82c0359 plus this milestone's uncommitted changes. The second slow-endpoint set includes ADR 0030.

| Scenario | Test phase | Compared | Median (spread over 3 runs) | Target |
|---|---|---|---|---|
| `slow-endpoint`, before ADR 0030 (`20261201T133207Z-slow-endpoint`) | 1 of the 20 endpoints hangs past the request timeout for 2 minutes | healthy endpoints' p95, test / control | 1.73 (1.33 to 2.17) | at most 1.2: missed |
| `slow-endpoint`, with ADR 0030 (`20261201T171036Z-slow-endpoint`) | the same | the same | 0.98 (0.98 to 0.98) | at most 1.2: met |
| `noisy-tenant`, 10× (`20261201T135337Z-noisy-tenant`) | 1 more tenant sends 10× a quiet tenant's rate for 2 minutes | quiet tenants' p95, test / control | 1.24 (1.09 to 15) | at most 2 (F-14 wasn't built yet) |
| `noisy-tenant`, 25× (`20261201T165358Z-noisy-tenant`) | 25× for 30 s | the same | 59.5 (20.1 to 81.5) | the same |
| `many-tenants` (`20261201T143603Z-many-tenants`) | 990 more tenants exist; idle ones send 10 of the 200 events/s, in turn | busy tenants' p95, test / control | 1.00 (1.00 to 1.01) | none set |

**In every run of every scenario,** every accepted event was delivered, and none was dead-lettered or left unfinished.

**What the runs show:**

- **Before ADR 0030, the slow endpoint made a herd.** Healthy endpoints' p95 was 100.8 ms in control and 172.4 ms (133.7 to 219.1) during the hang. Each delivery held by the open circuit was deferred to the end of the open period plus up to 5 s of jitter, so all of them came due together, at every probe and when the circuit closed. Their `run_at` was older than any new delivery's, so oldest-first claiming served them first. ADR 0030 has the queue samples.
- **With ADR 0030, the healthy endpoints didn't notice the hang.** Each held delivery now comes back at a random time over the next open period. Healthy p95 was 98.9 ms in control (95.6 to 99.9), 96.9 ms during the hang (94.0 to 98.1) and 98.9 ms after it (96.0 to 99.7). The most due tasks in any queue sample were 218, 43 and 40, against 295, 433 and 273 before.
- **The cost of ADR 0030 falls on the failing endpoint.** After it recovers, its held deliveries go out over up to one open period:
  - the queue drained 121 to 123 s after k6 stopped, against 10 to 13 s before;
  - for deliveries to it created in the after phase, p95 rose from 117.9 s to 200.9 s.

  In both versions its circuit was still open when it began answering again, so those deliveries also waited for the next probe.
- **The noisy tenant shows S-9 as designed.** These runs predate tenant fairness (F-14, measured [below](#tenant-fairness-f-14)), so claiming was oldest first. So quiet tenants wait behind the noisy tenant's backlog: nobody starves, but the wait can be long.
  - **At 10×,** the stack kept up in runs 1 and 3, with ratios of 1.09 and 1.24. Run 2 stalled: ingest took up to 5 s even in the control phase, and the quiet tenants' test p95 was 1.54 s. The stall began 41 s before PostgreSQL's next checkpoint, so the checkpoint doesn't explain it. Its cause isn't known, and the run is kept.
  - **At 25× for 30 s,** the quiet tenants' p95 was 5.92 s (4.78 to 8.32), against 102.1 ms in control. The backlog cleared 5 to 8.5 s after the burst ended.
  - **After the 25× burst,** the after phase's p50 was back to 50.5 ms at once. Its p95 was 2.42 s (1.05 to 4.91), because events in its first seconds were still queued behind the backlog.
  - **Run 3 of the 25× set stalled in its control phase,** at about 17:07:42 UTC, before any noisy traffic. For a few seconds the API couldn't get database connections, 29 requests got 503, and k6 dropped 1,117 iterations. That is why the control p95 spread reaches 237.3 ms. The cause isn't known.
- **The 25× scenario with a 2-minute burst isn't reported.** It overloaded the test harness as well as the stack. k6 logged thousands of connection resets from Colima's port forwarding, and up to 52% of a phase's requests failed. The ratios then measured the harness as much as the stack. Its results are kept in `loadtest/results/20261201T141445Z-noisy-tenant/`.
- **A thousand tenants made no difference at this rate.** Busy tenants' p95 was 99.7, 99.3 and 97.9 ms in the three phases, and idle tenants' p95 was 98.2 ms. That was expected: the claim query didn't look at tenants. F-14's claim does, and it is measured [below](#tenant-fairness-f-14).
- **Not measured:**
  - an outage longer than 2 minutes, where the herd ADR 0030 removes would have been larger;
  - tenant fairness, built in M8 and measured [below](#tenant-fairness-f-14);
  - any other machine.

### Tenant fairness (F-14)

`loadtest/run.sh`, run on 2026-12-02 on the same machine and stack. Code: commit 22c28a0 plus M8's uncommitted changes. Two versions of the claim were measured. The first, one task per partition per claim, with a full worker that backed off as if idle, missed the target and was replaced (ADR 0031, Context items 7 and 8). Each run also sampled the workers' claim sizes into `claims.csv`.

| Scenario | Claim | Compared | Median (spread over 3 runs) | Target |
|---|---|---|---|---|
| `noisy-tenant`, 25× for 30 s | oldest first (M7, `20261201T165358Z-noisy-tenant`) | quiet tenants' p95, test / control | 59.5 (20.1 to 81.5) | at most 2 |
| the same | one task per partition (`20261202T141734Z-noisy-tenant`) | the same | 83.4 (80.0 to 96.0) | missed |
| the same | even split (`20261202T151130Z-noisy-tenant`) | the same | 1.40 (1.15 to 1.40) | met |
| `noisy-tenant`, 10× for 2 minutes | oldest first (M7, `20261201T135337Z-noisy-tenant`) | the same | 1.24 (1.09 to 15) | at most 2 |
| the same | one task per partition (`20261202T135530Z-noisy-tenant`) | the same | 3.55 (1.55 to 8.55) | missed |
| the same | even split (`20261202T152749Z-noisy-tenant`) | the same | 1.07 (0.14 to 3.71) | met on the median, not in run 3 |
| `many-tenants` | even split (`20261202T154847Z-many-tenants`) | busy tenants' p95, test / control | 1.04 (0.97 to 1.12) | none set |
| the same | the same | busy tenants' p95, after / control | 5.49 (1.04 to 11.41) | none set |
| the same | oldest first, 22c28a0 run the same evening (`20261202T161151Z-many-tenants`) | busy tenants' p95, after / control | 1.03 (0.99 to 1.03) | none set |
| the same | even split, PostgreSQL logging slow statements (`20261202T164902Z-many-tenants-diagnostic`) | the same | 0.99 (0.86 to 1.00) | not a result: settings changed |

**In every run,** every accepted event was delivered, and none was dead-lettered or left unfinished.

**What the runs show:**

- **Fairness separates the noisy tenant from the quiet ones.** In the 25× burst, the quiet tenants' p95 was 128.5 ms (106.0 to 131.3) and the noisy tenant's 2.17 s (2.10 to 2.70). With oldest first they waited about the same: 5.92 s and 6.09 s.
- **The back-off fix raised throughput, and its effect can't be separated from fairness's.** During the burst the stack claimed up to 1,647 tasks/s (run 1's `claims.csv`), and the most due tasks in the queue were 1,205, 265 and 798, against 10,170, 7,561 and 5,726 with oldest first. Both changes are in the same runs, so the fall of the quiet tenants' ratio can't be split between them. The gap between quiet and noisy tenants within a run is fairness's alone.
- **One task per partition per claim was worse than oldest first.** A worker that backed off while full claimed many slots at a time, and a quiet tenant got one of them while the noisy tenant got the rest. Each quiet tenant needed 40 tasks/s and was served at about 29 to 31 while backed up.
- **At 10× the noisy tenant rarely builds a backlog, so stalls of the whole stack decide the ratio.** Run 1's control phase stalled (p95 798.3 ms), which gives its 0.14. Run 3 stalled in the test phase, with 2,854 due tasks and ingest p99 5.0 s. In that stall the quiet tenants' p95 was 344 ms and the noisy tenant's 15.6 s.
- **A thousand tenants cost nothing measurable while they were in use,** in the control and test phases.
- **Two `many-tenants` after phases stalled, and the cause isn't known.** In runs 1 and 2 the busy tenants' after-phase p95 was 500.1 and 1,047.7 ms, against 91.1 and 91.8 ms in control, and ingest p99 was 1.9 and 3.2 s. The same scenario on the M7 code that evening didn't stall in any of its 3 runs, nor did 3 runs of the fair claim with PostgreSQL logging statements over 200 ms. In those 3 runs no claim statement took over 200 ms and no lock wait was logged. The only stall was about 0.6 s, when 25 commits waited for the WAL flush at once. With 2 stalled runs of 6 on the fair claim, against 0 of 6 on the M7 code (M7's set and the A/B set), a regression isn't ruled out.
- **The claim's cost at this load:** each worker sent about 20 fair-pass and 10 fill-pass statements a second. The fill pass averaged under one task, so most of its statements found nothing. Between stalls PostgreSQL used about 35 to 45% CPU, as in M7.
- **Not measured:** more than 1,000 partitions with tasks, and fairness between workers.

### Running the load tests

**Running it.** Run `loadtest/run.sh [scenario] [runs]` from the repository. The scenario is `baseline` (the default, so `loadtest/run.sh 3` is the baseline run above), `noisy-tenant`, `slow-endpoint` or `many-tenants`. It needs Docker with Compose, k6, jq, curl, openssl and shasum. It starts the Compose project `steadyflow-load`, on ports 18080, 18081 and 19000, with a generated database password and operator key. It never reads `deploy/.env` or touches your own stack, and it removes its stack and volume afterwards. `RATE`, `WARMUP` and `TENANTS` change the load of every scenario, and `DURATION` the baseline's. The M7 scenarios also take `CONTROL`, `TEST` and `AFTER` (each phase's length), `NOISY_MULTIPLE`, `IDLE_TENANTS` and `IDLE_RATE`; `loadtest/scenarios.js` describes them.

To watch a run from a second terminal, use `loadtest/watch.sh`. Every 2 s it shows, from the database:
- the rate of accepted events and started attempts;
- the queue;
- the latency of events accepted 10 to 15 s ago;
- each container's CPU and memory.

It adds a little database load; the runs above were made without it.

## Security

Controls in place (M4 and earlier):

| Control | What it does | ADR |
|---|---|---|
| Tenant API keys | `sf_<key id>_<secret>`, with a 32-byte random secret. Only its SHA-256 is stored, compared in constant time. Keys are looked up on every request, not cached, so revocation, expiry and suspension apply from the next request. A tenant may hold several keys, each with an optional expiry | 0008 |
| Operator key | Only its SHA-256 is configured (`STEADYFLOW_OPERATOR_KEY_HASH`). It reaches only `/admin/v1`, and tenant keys never do. Unset, the operator API rejects everything | 0008 |
| Tenant isolation | Every tenant query is scoped by the authenticated tenant id; another tenant's resource gets 404, so its existence isn't revealed | design 6.1 |
| Status codes that reveal little | A wrong, revoked or expired key gets 401. Only a valid key of a suspended tenant gets 403, because the secret is checked first | 0008 |
| Tenant suspension | The operator suspends or reactivates a tenant; a suspended tenant's API requests get 403 | 0008 |
| Rate limits | Token buckets per tenant for ingest and for the rest of the API, in PostgreSQL. Failed authentication is throttled per client address before any key lookup. `X-Forwarded-For` is trusted only from a configured proxy | 0017 |
| Outbound URL policy (SSRF) | Endpoint hosts are resolved and every address is checked against loopback, private, link-local, unique-local, carrier-grade NAT, multicast and unspecified ranges, on save and before each send. Redirects are never followed | 0018 |
| Signed webhooks | Standard Webhooks HMAC-SHA256 over id, timestamp and body, so receivers can check origin and integrity and reject replays older than 5 minutes | 0010 |
| Secret rotation | Overlapping secrets for a grace period, or an immediate cut-off for a leaked secret | 0025 |
| Size and time limits | Event payloads are capped at 256 KB. Outbound calls have connect and request timeouts, and at most `http.max-response-bytes` (1 KB) of a response is read | 0015 |
| Secrets kept out of logs | API keys, signing secrets and the operator key are never logged. The types that hold them print as redacted, and secrets are returned only once, when created | 0008, 0011 |
| No secrets in the repository | Database password and operator key hash come from the environment; `deploy/.env` is ignored by git | |

Known limitations:

**Known limitation (ADR 0011).** Endpoint signing secrets are stored in plaintext in PostgreSQL, because computing an HMAC needs the original secret. Anyone with read access to the database can read them. They are never logged and never returned after the endpoint is created.

**Known limitation (outbound URL policy, DNS rebinding).** The HTTP client looks the host up again when it connects, so a hostile DNS server can answer our check with a public address and the client with a private one. The JVM's DNS cache (30 seconds by default) usually gives both lookups the same answer, which narrows the gap without closing it. Spring Boot 4.1's `InetAddressFilter` was tested as a fix (ADR 0018) and has the same gap with the JDK client. A production deployment should send webhooks through a filtering egress proxy, or run workers on a network that can't reach internal services.

**Known limitation (rate limits).** The failed-authentication throttle is kept in memory by each API instance, so with several instances an address gets up to that many times the burst. Its map forgets the least recently used address first, so an attacker cycling through many addresses can push others out of it. Each limited tenant request costs one extra database write, and the load tests have not yet measured what that costs a single very busy tenant (ADR 0017).

**Known limitation (tenant suspension).** Suspension rejects the tenant's API requests, so it can't send new events, but deliveries already accepted keep running until they are delivered or dead-lettered. A tenant with no working key left can't create one itself; the operator issues it a new one.

**Known limitation (operator key).** There is one operator key, shared by whoever operates the service. It has no expiry, and changing it means changing the configured hash and restarting. Operator actions are recorded only in the application log.

**Known limitation (API keys and secrets).** The number of keys a tenant can create is not capped, only rate limited. `last_used_at` is accurate to about `api-keys.last-used-interval` (1 minute). If a rotation's response is lost, its new secret can't be read back; rotate again, and the receiver's older secret stays valid until its original deadline (ADR 0025). Expired secrets are deleted by retention once they have been expired for `retention.completed`.

**Known limitation (transport).** The local stack serves plain HTTP on the host's loopback interface. TLS for the API is left to a reverse proxy in front of it, and webhooks are sent to whatever scheme the endpoint URL uses, `http` included.

## Roadmap

- [x] Phase 0: Requirements ([docs/requirements.md](docs/requirements.md))
- [x] Phase 1: System design ([docs/design.md](docs/design.md))
- [x] Phase 2: ADRs and plan ([docs/adr/](docs/adr/), [docs/plan.md](docs/plan.md))
- [x] Phase 3: Build, one milestone at a time
  - [x] M0: build skeleton and local stack
  - [x] M1: engine happy path
  - [x] M2: webhook path end to end
  - [x] M3: engine reliability
  - [x] M4: protection and security
  - [x] M5: chaos suite and metrics
  - [x] M6: retention and load baseline
  - [x] M7: Should items (delayed steps, replay, advanced load scenarios)
  - [x] M8: Could items (tenant fairness, sagas)
- [ ] Future work, not scheduled: encrypted signing secrets (AES-GCM) and self-service signup

## Documentation

- [Inside steadyflow](docs/explainer.html), the place to start: a step-by-step visual model of the main scenarios (a delivery, a worker crash, a frozen worker, retries, the circuit breaker, a saga and tenant fairness), showing the real table rows, tokens and SQL. Open the file in a browser; it is a scripted model and doesn't connect to a running system.
- [Requirements](docs/requirements.md)
- [System design](docs/design.md)
- [Architecture decision records](docs/adr/) (0002 to 0033 accepted)
- [Build plan](docs/plan.md)
- [Learning notes](docs/learning-notes.md)

## License

[MIT](LICENSE), copyright 2026 Aditya Raj Shit.

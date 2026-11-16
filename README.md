# steadyflow

Durable workflow engine with a multi-tenant webhook delivery service (Java 21, Spring Boot, PostgreSQL).

**Status: building (Phase 3). Milestones M0 (skeleton and local stack) and M1 (engine happy path) are done. No webhook features exist yet.**

What exists today: the Maven multi-module build, one application image that runs as an API or worker process, a Docker Compose stack with health checks, and the engine's happy path: workflows defined in Java as ordered steps, idempotent start, `SKIP LOCKED` claiming with leases and fencing tokens, fenced completion with completion hooks, and a worker runtime on virtual threads. Retries with jitter, heartbeats, timeouts and dead-letter requeue are not built yet (M3). Everything under "Planned scope" is still to be built; this README is updated as features are built and measured.

## Goal

Build a workflow engine whose state lives in PostgreSQL, so that work survives process crashes, and use it to power a webhook delivery service that serves multiple tenants reliably. The project is also an exercise in designing, testing and documenting a failure-tolerant system, with each significant decision recorded in an ADR.

## Planned scope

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
- Self-service signup

## Non-goals

- UI
- Workflow DSL
- Multi-region deployment
- Kafka
- Kubernetes

## Planned stack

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

Start the stack (PostgreSQL, one API container, two worker containers):

```sh
cd deploy
cp .env.example .env        # local-only database password; .env is ignored by git
docker compose up --build -d
docker compose ps           # all four containers should become "healthy"
curl http://127.0.0.1:8080/actuator/health
docker compose down         # add -v to also delete the database volume
```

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

## Roadmap

- [x] Phase 0: Requirements ([docs/requirements.md](docs/requirements.md))
- [x] Phase 1: System design ([docs/design.md](docs/design.md))
- [x] Phase 2: ADRs and plan ([docs/adr/](docs/adr/), [docs/plan.md](docs/plan.md))
- [ ] Phase 3: Build, one milestone at a time
  - [x] M0: build skeleton and local stack
  - [x] M1: engine happy path
  - [ ] M2: webhook path end to end
  - [ ] M3 to M8: see [docs/plan.md](docs/plan.md)

## Documentation

- [Requirements](docs/requirements.md)
- [System design](docs/design.md)
- [Architecture decision records](docs/adr/) (0002 to 0020 accepted)
- [Build plan](docs/plan.md)
- [Learning notes](docs/learning-notes.md)

## License

[MIT](LICENSE), copyright 2026 Aditya Raj Shit.

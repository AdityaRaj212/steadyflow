# steadyflow

Durable workflow engine with a multi-tenant webhook delivery service (Java 21, Spring Boot, PostgreSQL).

**Status: design phase. Implementation has not started.**

Nothing described below exists yet. This README describes the intended scope; it will be updated as features are built and measured.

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
- JUnit 5 and Testcontainers (tests)
- k6 (load tests)
- Micrometer (metrics)

The stack may be refined by ADRs in [docs/adr/](docs/adr/). Further dependencies are added only after discussion and, where significant, an ADR.

## Roadmap

- [x] Phase 0: Requirements ([docs/requirements.md](docs/requirements.md))
- [x] Phase 1: System design ([docs/design.md](docs/design.md))
- [ ] Phase 2: ADRs and plan ([docs/adr/](docs/adr/), [docs/plan.md](docs/plan.md), draft)
- [ ] Phase 3: Build, one milestone at a time

## Documentation

- [Requirements](docs/requirements.md)
- [System design](docs/design.md)
- [Architecture decision records](docs/adr/) (0002 to 0019 proposed)
- [Build plan](docs/plan.md) (draft)

## License

[MIT](LICENSE), copyright 2026 Aditya Raj Shit.

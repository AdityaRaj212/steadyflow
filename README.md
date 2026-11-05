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
- Per-tenant API key authentication
- Workflows defined in Java code as ordered steps
- A README with measured results (only numbers produced by scripts in this repo)

### Should

- Delayed steps that survive restarts (durable timers)
- Replay API
- Advanced k6 scenarios (noisy tenants, slow endpoints)

### Could

- Tenant fairness
- Sagas

## Non-goals

- UI
- Workflow DSL
- Multi-region deployment
- Kafka
- Kubernetes

## Planned stack

- Java 21
- Spring Boot 3, Maven multi-module build
- PostgreSQL
- Docker Compose (local runs)
- JUnit 5 and Testcontainers (tests)
- k6 (load tests)
- Micrometer (metrics)

The stack may be refined by ADRs in [docs/adr/](docs/adr/). Further dependencies are added only after discussion and, where significant, an ADR.

## Roadmap

- [ ] Phase 0: Requirements ([docs/requirements.md](docs/requirements.md), draft)
- [ ] Phase 1: System design (`docs/design.md`)
- [ ] Phase 2: ADRs and plan (`docs/adr/`, `docs/plan.md`)
- [ ] Phase 3: Build, one milestone at a time

## Documentation

- [Requirements](docs/requirements.md)
- [Architecture decision records](docs/adr/)

## License

[MIT](LICENSE), copyright 2026 Aditya Raj Shit.

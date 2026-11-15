# 0013. Tenant fairness: oldest-first now, round-robin claiming as an option

- Status: Accepted (2026-11-14)
- Date: 2026-11-12

## Context

A burst from one tenant must not block other tenants indefinitely (S-9, Must). Stronger fairness is a Could (F-14). The approved scale is 10 to 50 tenants. The owner asked how the approach behaves at thousands of tenants. See [design.md](../design.md), D11.

PostgreSQL 18 documentation: locking clauses "cannot be specified with" `GROUP BY`, `HAVING` or `WINDOW`, and a locking clause in a sub-SELECT locks "those [rows] returned to the outer query by the sub-query". The page doesn't mention `LATERAL`.

## Options considered

1. **Oldest-first by `run_at`, plus per-tenant rate limits**: starvation-free, because a waiting task's `run_at` never changes and every new task has a later one. Rate limits (ADR 0017) cap how much backlog any tenant can create.
2. **Round-robin per tenant with a `LATERAL` claim**: a small `partition` table ordered by `last_served_at`, then up to K due tasks per tenant through `FOR UPDATE SKIP LOCKED` inside a `LATERAL` subquery, using an index on `(partition_key, run_at)`.
3. **A ready-tenant queue**: one row per tenant *with due work*, claimed with `SKIP LOCKED` and rotated. Cost grows with active tenants rather than total tenants. This is the design for thousands of tenants.
4. **A worker pool per tenant**: doesn't scale, and capacity sits idle.
5. **Grouping or window functions in the claim**: PostgreSQL forbids locking clauses with them.

## Decision

The Must uses option 1. If F-14 is built, it uses option 2, after a test confirms PostgreSQL accepts the `LATERAL` locking form and measures its cost. Option 3 is documented as the path beyond the approved scale, not built.

## Consequences

- The engine carries an opaque `partition_key` (the tenant ID) on every task from the start, so F-14 needs no data migration.
- Without F-14, a quiet tenant's latency during another tenant's burst is bounded by the other tenants' rate limits, not by fair scheduling. The noisy-tenant load test measures it.
- A 1,000-mostly-idle-tenant load scenario (F-13-ii) measures whether the claim path slows as tenant count grows.

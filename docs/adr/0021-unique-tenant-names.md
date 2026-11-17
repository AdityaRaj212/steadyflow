# 0021. Unique tenant names

- Status: Accepted (2026-11-18)
- Date: 2026-11-18

## Context

A tenant is one client organisation of steadyflow. The operator creates tenants with `POST /admin/v1/tenants` (F-22, ADR 0008), and each tenant then holds its own API keys. Milestone M2 stored the tenant name as a free-text label with no uniqueness rule, so two tenants could share a name.

Manual testing of M2 showed two problems with that:
- `GET /admin/v1/tenants` can list two tenants called "Acme", and the operator can't tell which is which except by id.
- If a create request times out and the operator retries it, a second tenant with a second API key is created. The first key can't be recovered, because only its hash is stored (ADR 0008), so the first tenant is left orphaned.

The owner decided that tenant names must be unique.

## Options considered

1. **No rule (M2 behaviour)**: names are labels and the id is the identity. This is the simplest option and allows two unrelated organisations with the same name. The drawbacks are the confusion and the orphaned tenants described above.
2. **Unique name, ignoring case and surrounding spaces**: a unique index on `lower(name)`, with the service stripping surrounding spaces before inserting. A retry or a second create gets 409 and creates nothing. Two genuinely different organisations with the same name must be told apart in the name itself, for example "Acme (EU)".
3. **An `Idempotency-Key` header on tenant creation**: a retry returns the original tenant. This handles the retry case but not the confusion, and the retry can't return the original API key anyway, because the plaintext isn't stored.

## Decision

Option 2. It fixes both problems with one index and no new mechanism. The insert uses `ON CONFLICT ((lower(name))) DO NOTHING RETURNING ...`, so a taken name gives no row and the service answers 409 before creating a key. Catching a unique-violation exception instead would abort the surrounding transaction in PostgreSQL. Two concurrent creates with the same name are serialised by the unique index: the second waits for the first to commit and then gets 409.

`lower()` follows the database's collation rules. That is enough for telling names apart, but it is not full Unicode case folding.

## Consequences

- A retried create after a timeout gets 409. The operator finds the tenant with `GET /admin/v1/tenants`. Until key management exists (M4), there is no way to issue a new key for it if the first response was lost.
- Migration V3 fails on a database that already holds duplicate names. Those duplicates have to be renamed or removed first. On a local development database, `docker compose down -v` is the simple route.
- Endpoint uniqueness is a separate question and is unchanged: a tenant may register several endpoints with the same URL.

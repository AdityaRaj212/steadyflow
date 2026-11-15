# 0017. Token-bucket rate limiting, with tenant buckets in PostgreSQL

- Status: Accepted (2026-11-14)
- Date: 2026-11-12

## Context

Requests are rate limited per tenant on ingest and on the management API, and per client address on failed authentication. Limited requests get 429 with `Retry-After` (F-21, S-13). steadyflow runs one API instance today, but limits must stay correct if the API is later scaled out. The owner preferred Redis if it didn't add significant complexity, and PostgreSQL otherwise. See [design.md](../design.md), D15.

Verified in the PostgreSQL 18 documentation (INSERT): when an `ON CONFLICT DO UPDATE ... WHERE` condition isn't satisfied, "the row will not be returned". The IETF `RateLimit` / `RateLimit-Policy` header draft is still an Internet-Draft (revision 11, May 2026), not an RFC.

## Options considered

1. **In memory per API instance**: fastest, but with K instances each tenant gets K times its limit.
2. **One PostgreSQL row per tenant and limit**, refilled and spent in one atomic upsert: exact across any number of instances, with no new infrastructure.
3. **PostgreSQL with token leasing**: each instance takes tokens in batches. Fewer writes, more code, slight under-admission.
4. **Redis with a Lua token bucket**: fast and exact, but adds a container, a client dependency and a new failure mode (allow or block requests when Redis is down). About half a day to a day of extra work, and option 2 already covers multi-instance use.
5. **Limits at an nginx proxy**: no knowledge of tenants or overrides.

## Decision

- **Algorithm**: token bucket (refill rate R, burst B per limit). Tenants can have per-tenant overrides.
- **Tenant limits**: option 2. One `INSERT ... ON CONFLICT DO UPDATE ... WHERE <tokens available> RETURNING` refills by elapsed database time and takes a token. No returned row means 429. It runs as its own short statement before the ingest transaction.
- **Failed-authentication limit per client address**: option 1, in a bounded map that forgets old entries. Writing attacker-chosen keys to PostgreSQL would let an attacker drive database writes, and an approximate throttle is enough here. `X-Forwarded-For` (the header a proxy uses to pass on the client address) is trusted only from configured proxies.
- **Responses**: 429 with `Retry-After`. The draft `RateLimit` headers are not adopted while they remain a draft.
- The limiter sits behind a `RateLimiter` interface. Tests use a fake with a controllable clock, and option 3 or 4 can replace the implementation without touching callers.

## Consequences

- One extra write per limited request type. All of one tenant's requests take turns on its row, and the noisy-tenant load test measures whether that becomes a bottleneck.
- If PostgreSQL is down, ingest is down anyway, so the limiter adds no new failure mode.
- Moving to Redis later is a new ADR. Rate-limit counters are throwaway data, so that move would not break "PostgreSQL is the single source of truth".

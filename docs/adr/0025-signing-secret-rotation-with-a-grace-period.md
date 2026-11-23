# 0025. Signing-secret rotation with a grace period

- Status: Accepted (2026-11-23)
- Date: 2026-11-23

## Context

Requirements Q-5 and ADR 0010 say an endpoint may have two active signing secrets during rotation, and every request carries one `v1,` signature per active secret, so a receiver holding either one accepts it. Design section 6.1 has `POST /v1/endpoints/{id}/secrets/rotate`: a new secret, with the old one valid for a grace period. Neither says how long the grace is, what a second rotation during a grace period does, or how a tenant whose secret has leaked ends the old one at once.

Two facts shape the answer:

- **A secret is shown once** (ADR 0011). If the rotate response is lost, for example to a client timeout after the commit, the tenant never learns the new secret and must rotate again. The receiver still holds the oldest secret, so that is the one that must keep working.
- **Every active secret costs an HMAC and about 50 bytes of header on every delivery.** Rotation is a management request, rate limited at 20 per second per tenant by default (ADR 0017), so without a cap a tenant could pile up thousands of active secrets within one grace period.

## Options considered

1. **Exactly two: a rotation during a grace period ends the older previous secret at once.** It matches "two active" literally. But a retried rotation after a lost response ends the secret the receiver actually holds, and deliveries start failing signature checks straight away.
2. **Refuse a rotation while one is in progress (409), unless it ends the old secrets now.** It also keeps two. After a lost response, though, the tenant can neither learn the new secret nor rotate again without breaking the receiver.
3. **Each rotation caps every older secret's expiry at now + grace and never extends one, with a limit on active secrets.** A retried rotation leaves the receiver's secret valid until its original deadline. A grace of zero ends every older secret now, which is the response to a leak. The limit bounds the signing cost.
4. **An `Idempotency-Key` on rotate.** A retry would return the same secret, which means storing the response, a plaintext secret, a second time. That adds a copy of every secret for a rare case.

## Decision

Option 3.

- `POST /v1/endpoints/{id}/secrets/rotate`, with an optional body `{"grace_seconds": n}`.
- **Grace.** `steadyflow.secrets.rotation-grace` (default 24h) is both the default grace and the longest one a request may ask for. `grace_seconds` may shorten it, down to 0.
- **Older secrets.** Each active older secret's expiry becomes `least(expires_at, now() + grace)`, so a rotation can shorten a deadline but never extend one. With a grace of 0, every older secret ends immediately.
- **Limit.** `steadyflow.secrets.max-active` (default 3, at least 2) bounds how many secrets may be active after a rotation. A rotation that would exceed it gets 409 and changes nothing. The message gives when the oldest secret expires, and says that a grace of 0 rotates at once.
- **Concurrency.** One transaction, holding a row lock on the endpoint, does everything: it shortens the older secrets, checks the limit and inserts the new secret. Without the lock, two concurrent rotations could each miss the other's new secret and leave two secrets that never expire.
- The response holds the new secret, once, and every active secret's id, creation time and expiry, never their values.
- Times use the database clock, as signing does when it selects the active secrets.

## Consequences

- With the defaults, the common rotation behaves as the requirement says: two secrets for 24 hours, then one. A retried rotation briefly makes it three, and nothing breaks.
- A leaked secret is ended with `{"grace_seconds": 0}`. Deliveries signed before that, and still being retried, are re-signed at send time, so their next attempt carries only the new signature.
- The number of active secrets can now exceed two, up to `max-active`. This extends Q-5's "two active during rotation" rather than contradicting it, and is recorded here for that reason.
- Expired secret rows are kept, one per rotation. They are small, and the retention job (F-23, M6) can delete them later.
- Receivers must accept a request when any `v1,` signature in the header verifies. This is how the Standard Webhooks specification uses multiple signatures for rotation (ADR 0010), and the test receiver checks this way.

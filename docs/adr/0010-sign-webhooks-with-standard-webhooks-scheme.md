# 0010. Sign webhooks with the Standard Webhooks scheme

- Status: Accepted (2026-11-14)
- Date: 2026-11-12

## Context

Receivers must be able to verify that a webhook came from steadyflow, wasn't altered, and isn't an old captured request being replayed (F-6, F-17). Secrets are per endpoint, and two are active during rotation (requirements Q-5). See [design.md](../design.md), D8.

Verified in the Standard Webhooks specification (v1.0.0, `spec/standard-webhooks.md`):

- Headers: `webhook-id`, `webhook-timestamp` (integer Unix seconds) and `webhook-signature`.
- Signed content: `msg_id.timestamp.payload`. The payload sent must be byte-identical to the payload signed.
- Signature: `v1,<base64 HMAC-SHA256>`. Multiple signatures are space-delimited, for zero-downtime rotation. `v1a` is an ed25519 variant.
- Secrets: random, between 24 and 64 bytes, base64-encoded with a `whsec_` prefix, and unique per endpoint.
- Receivers should verify the timestamp is "within some allowable tolerance" (no number is given), use `webhook-id` as an idempotency key, and compare signatures in constant time.

## Options considered

1. **Standard Webhooks, symmetric `v1`**: a published spec with existing verification libraries for receivers.
2. **A custom scheme** (e.g. Stripe-style `t=...,v1=...`): works just as well, but is harder to defend and needs custom receiver code.
3. **Asymmetric `v1a` (ed25519)**: receivers hold only a public key. The requirements specify HMAC, and it adds key management.
4. **Sign only the body**: allows old requests to be replayed.

## Decision

Option 1:

- `webhook-id` is the event ID, the same on every attempt and replay.
- Timestamp and signature are computed at send time.
- Secrets are 32 random bytes, shown to the tenant as `whsec_<base64>`.
- During rotation, the request carries one `v1,` signature per active secret.
- We document a **5-minute** timestamp tolerance for receivers (our choice; the spec gives no number), and the test receiver enforces it.

## Consequences

- Receivers can use any Standard Webhooks library to verify.
- Because the body must be byte-identical, events are stored as raw bytes (`bytea`), not `jsonb`.
- A replay produces a new timestamp and signature but the same ID, so receivers deduplicate it.
- The spec's payload shape (`type`, `timestamp`, `data`) is a recommendation. steadyflow sends the tenant's bytes unchanged.

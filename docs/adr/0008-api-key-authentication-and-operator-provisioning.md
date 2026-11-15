# 0008. API key authentication and operator provisioning

- Status: Accepted (2026-11-14)
- Date: 2026-11-12

## Context

Tenants authenticate with API keys that they can create, list, revoke and expire (F-19). An operator creates and suspends tenants (F-22). Self-service signup is a Could (F-24). There is no UI. Keys must never be stored in plaintext. See [design.md](../design.md), D6 and section 6.1.

## Options considered

1. **Hashed API keys plus an operator key, checked by one servlet filter.**
2. **Spring Security**: a large dependency and a new configuration model for two header checks.
3. **Store keys in plaintext**: one leaked database exposes every key.
4. **Hash keys with bcrypt or Argon2**: built to slow down guessing of low-entropy passwords. Random 32-byte secrets don't need it, and it would add latency to every request.
5. **Create tenants only with a seed script**: not usable by a real operator.

## Decision

Option 1.

- A tenant key has the form `sf_<key id>_<secret>`, where the secret is 32 bytes from `SecureRandom`. It is sent as `Authorization: Bearer <key>`.
- The `api_key` table stores the key ID and the SHA-256 hash of the secret, plus `expires_at`, `revoked_at` and `last_used_at`.
- Authentication: look up the key ID, reject the key if it is revoked or expired or its tenant is suspended, hash the presented secret, and compare with `MessageDigest.isEqual`, which takes the same time wherever the bytes differ.
- `last_used_at` is written at most once a minute per key.
- The operator key's SHA-256 hash comes from configuration. It authenticates only `/admin/v1` routes, and tenant keys never reach them.
- An unknown or bad key gets 401. A suspended tenant gets 403. Another tenant's resource gets 404.

## Consequences

- Key rotation without downtime: create a new key, move clients over, revoke the old one.
- Revocation takes effect on the next request, because keys aren't cached past their database lookup.
- Failed authentication is rate limited per client address (ADR 0017).
- Self-service signup (F-24) would need users, password hashing and email verification, and gets its own ADR if built.

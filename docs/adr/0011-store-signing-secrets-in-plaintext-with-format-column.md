# 0011. Store signing secrets in plaintext, with a format column

- Status: Accepted (2026-11-14)
- Date: 2026-11-12

## Context

HMAC signing needs the original secret, so unlike API keys, signing secrets can't be hashed. External secrets management is a non-goal. The owner chose plaintext for now and encryption later "if time permits", and asked for a small, backward-compatible path. See [design.md](../design.md), D9.

## Options considered

1. **Plaintext in PostgreSQL, with a `secret_format` column from the start.**
2. **AES-GCM encryption now**, using the JDK's built-in cipher and a master key from an environment variable: a database dump alone becomes useless, at the cost of master-key handling and more code on the delivery path.
3. **An external secrets manager (e.g. Vault)**: a non-goal.

## Decision

Option 1. Every `endpoint_secret` row has `secret_format = 'PLAINTEXT'`. Moving to option 2 later needs no breaking change:

1. Add an encrypting writer: new secrets are stored as `AES_GCM_V1`.
2. The code that reads secrets accepts both formats.
3. A one-off job re-encrypts the old rows.

## Consequences

- Anyone with database read access can read signing secrets. This is documented as a known limitation in the README.
- Secrets are still never logged and never returned in full after creation.
- The future switch touches one reader/writer class and adds one migration.

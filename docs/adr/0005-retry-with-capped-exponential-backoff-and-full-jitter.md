# 0005. Retry with capped exponential backoff and full jitter

- Status: Accepted (2026-11-14)
- Date: 2026-11-12

## Context

Failed work is retried with backoff and jitter, and each retry's due time is stored durably (F-4, S-4). Retries of a webhook delivery must not hammer a struggling receiver, and deliveries that failed together must not all retry at the same instant. See [design.md](../design.md), D3.

Sources checked:

- AWS Architecture Blog, "Exponential Backoff And Jitter": "Of the jittered approaches, 'Equal Jitter' is the loser... The decision between 'Decorrelated Jitter' and 'Full Jitter' is less clear. The 'Full Jitter' approach uses less work, but slightly more time." (The article's formulas are images, so they aren't quoted here.)
- Standard Webhooks specification: 2xx is success. 3xx is a failure (receivers should update their URL rather than be redirected). 410 Gone means the endpoint should be disabled. 429, 502 and 504 mean "throttle". "The rest of the status codes should be treated as a failure." It recommends exponential backoff with jitter, a retry schedule spanning several days, honouring `retry-after`, and a timeout of 15 to 30 seconds.

## Options considered

1. **Fixed delay**: simple, but keeps hammering a struggling receiver.
2. **Exponential, no jitter**: deliveries that failed together retry together.
3. **Exponential with equal jitter**: the article's worst performer among the jittered variants.
4. **Exponential with decorrelated jitter**: comparable to full jitter, but each delay depends on the previous one, which is harder to explain and test.
5. **Capped exponential with full jitter**: the delay before retry *n* is a uniformly random value between 0 and `min(cap, base × 2^n)`.

## Decision

Option 5. `base`, `cap` and `max_attempts` form a per-step retry policy with configured defaults. A retry's due time is the task's `run_at`.

Webhook response classification follows the Standard Webhooks spec. The owner chose this on 2026-11-13. It replaces the Phase 1 rule in design.md D3, which failed other 4xx and 3xx at once:

| Outcome | Result |
|---|---|
| 2xx | Completed |
| Connection error, timeout, any non-2xx status (3xx, 4xx, 5xx) | Retry until `max_attempts`, then dead-letter |

- Redirects are still never followed (ADR 0018). A 3xx is recorded as a failed attempt and retried at the same URL.
- Fail (dead-letter without retrying) is kept for permanent conditions found before sending, such as an endpoint URL rejected by the outbound URL policy (ADR 0018).

Why the change: under the Phase 1 rule, a receiver that misbehaves briefly would send every event in that window straight to the dead-letter queue. A 401 during a bad deploy is an example. Retrying until `max_attempts` costs some useless retries against an endpoint that is truly broken. Backoff and the attempt limit keep that cost bounded.

## Consequences

- The retry schedule is easy to test: with a seeded random source, every delay is within known bounds.
- Defaults are chosen in Phase 3. Chaos tests use short values. The spec's multi-day schedule is reachable through configuration (a cap measured in hours, more attempts).
- Honouring `Retry-After` on 429 and 503 is not built yet. It is first on the cut line.
- 410 Gone is retried like any other non-2xx status. Disabling the endpoint automatically, as the spec suggests, is a possible later addition.
- The circuit breaker (ADR 0012) still counts only timeouts, connection errors, 5xx and 429 as failures. A 4xx means the endpoint is up and answering quickly, so it doesn't tie up worker slots, and only the retry limit applies to it.
- A tenant whose endpoint keeps rejecting requests sees deliveries reach the dead-letter queue after `max_attempts` instead of at once. The delivery log shows each attempt's status code, so the cause is visible early.

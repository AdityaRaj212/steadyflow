# 0030. Spread deliveries held by an open circuit over the open period

- Status: Accepted
- Date: 2026-12-01

## Context

The requirements (section 3) set an isolation target: while one endpoint times out on every request, healthy endpoints' p95 delivery latency stays within 1.2× of baseline. ADR 0012 expected the circuit breaker and the bulkhead to meet it. It noted that the tasks held by an open circuit are claimed and deferred again about once per open period, and said a load test would show whether that churn matters.

The M7 `slow-endpoint` load scenario (F-13-ii) shows that it matters. Three runs of `loadtest/run.sh slow-endpoint 3` on 2026-12-01 (`loadtest/results/20261201T133207Z-slow-endpoint/`) used 200 events/s over 20 endpoints. One endpoint hung on every request for 2 minutes. Healthy endpoints' accepted-to-first-attempt p95 during the hang was 1.73× the control phase's (median; 1.33 to 2.17 over the runs). In the control phase it was 100.8 ms. Two minutes later, once the endpoint answered again, the ratio was 1.01.

The cause is a thundering herd that the current deferral rule creates:

- While the circuit is open, each delivery to the endpoint defers to `open_until` plus a random jitter of up to `circuit.defer-jitter` (5 s). Every held delivery, old or new, comes due in the same 5 s.
- They come due together at every probe. In run 1, about 2,200 held tasks came due at 13:37:02, and the queue's due count rose from about 20 to 295 in the next sample. The probe failed, so they were all deferred again to the next `open_until`. When the circuit closed at 13:39:13, about 4,700 came due at once.
- Their `run_at` is earlier than any new healthy delivery's, so oldest-first claiming serves the herd first. Healthy deliveries wait behind it.

The herd grows with the outage. It holds one task for each delivery to the endpoint since it failed, and at the 10-minute `circuit.open-cap` it comes due every 10 minutes. So a long outage would be worse than the 2 minutes measured.

## Options considered

1. **Change the target, not the code.** A p95 of 172 ms is still far below the 1 s delivery target. But the herd grows with the outage's length, so the measured ratio understates a real outage. Rejected on its own.
2. **Spread each held delivery over the next open period.** A delivery held by an open circuit defers to a random time in `[open_until, open_until + open period]`, where the open period is the circuit's current one (30 s, doubling to the 10-minute cap). It doesn't defer to `open_until` plus 5 s. The held tasks then come due at a steady rate, about their arrival rate, instead of all at once. They are still claimed about once per period, so the churn stays, but it's smooth. When the circuit closes, they return over up to one open period, not within 5 s. That slows recovery for the failing endpoint only, whose deliveries are already late. This is a webhook-side change in one place, `CircuitBreaker`. It needs no migration, and the engine is unchanged.
3. **A gate key on tasks (ADR 0012's follow-up).** Tasks carry an opaque gate key (the endpoint's ID), and the claim query skips tasks whose gate is closed. Held tasks aren't claimed at all while the circuit is open, which removes the churn as well as the herd. But it changes the engine's schema and claim query and needs a new index. The engine must stay unaware of webhooks, so the gate has to be generic. And when a gate opens, every held task becomes claimable at once: that's the herd again, at recovery. That needs its own pacing.
4. **Park held deliveries outside the queue** (a webhook table) and release them at a paced rate when the circuit closes. This removes the churn and controls recovery. But the engine would need a way to suspend a step until something outside it signals, which is a new engine feature, and it is the most work.
5. **Order the claim by something other than `run_at`** for deferred tasks, so they don't jump ahead of new work. This changes the engine's ordering for every workflow, and makes "oldest first", the basis of the S-9 argument (design D11), harder to reason about.

## Decision

Proposed: **option 2**, and run the `slow-endpoint` scenario again (3 runs) to check it against the target.

- A delivery held by an OPEN circuit defers to `open_until + random(0, open period]`. The open period is read from the circuit's row, from `openings` through `CircuitRules.openPeriod`, so no column is added.
- `circuit.defer-jitter` still spreads the short waits that have no open period to wait out: while a probe is in flight (HALF_OPEN, which waits until now plus jitter), and when another worker has just won the probe.
- The rule is in `CircuitBreaker` and covered by unit tests on the times it returns.

If option 2 doesn't bring the ratio within 1.2×, option 3 is the next step, with its own ADR.

## Consequences

- At a steady arrival rate, held deliveries come due at about the rate they arrived, whatever the length of the outage. So there are no bursts for healthy deliveries to queue behind.
- After the endpoint recovers, its held deliveries take up to one open period to go out (at most `circuit.open-cap`, 10 minutes), not a few seconds. New deliveries go out at once, so they can overtake older held ones. Delivery order was never guaranteed (README), and receivers deduplicate on `webhook-id`.
- The churn of ADR 0012 remains. Each held delivery is still claimed once per open period, about one extra claim per held delivery per period, now spread out.
- `delivery.max-age` (24 h) is still checked on each claim. Spreading moves a held delivery at most one open period later, which is negligible against 24 h.
- The ratio is measured against a p95 of about 100 ms, set mostly by the polling interval (README, Measured results). So the target allows about 20 ms. If option 2 gets close but not under it, that is worth a separate look at the target, with its own ADR.

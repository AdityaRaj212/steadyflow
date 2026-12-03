# Load scenario many-tenants: 3 runs

- Started: 2026-12-02T16:11:52Z
- Commit: 22c28a0, working tree clean, extracted with git archive for an A/B run
- Machine: Mac16,12, Apple M4, 10 cores, 16 GB memory
- Docker engine: 4 CPUs, 7.7 GiB memory. Other containers running at the start: steadyflow-worker-2 steadyflow-api-1 steadyflow-worker-1 steadyflow-receiver-1 steadyflow-postgres-1 
- k6: k6 v2.4.0 (commit/devel, go1.27.4, darwin/arm64), on the host, reaching the API through the engine's port forwarding
- Stack: deploy/docker-compose.yml (PostgreSQL 18.7, 1 API and 2 worker containers, test receiver), application.yaml defaults, fresh database each run
- Load: 30s of warm-up (not reported), then control, test and after phases of 2m, 2m and 2m. 10 busy and 990 idle tenants exist. Control and after: the busy tenants send 200 events/s. Test: the same total, 10 events/s of it from the idle tenants in turn. 2 endpoints per tenant, both subscribed to every event, about 1 KB payloads
- Script: `loadtest/run.sh many-tenants 3`, k6 script `loadtest/scenarios.js`, delivery SQL `loadtest/scenarios.sql`

## Per run

| Run | k6 exit | Drained | Drain after k6 (s) | Most due tasks in the queue | Oldest due task, worst sample (s) |
|---|---|---|---|---|---|
| 1 | 0 | true | 0 | 54 | 0.1 |
| 2 | 0 | true | 0 | 38 | 0.1 |
| 3 | 99 | true | 0 | 228 | 0.6 |

Delivery, by phase and endpoint group. Latency is accepted -> first attempt, in ms. Tail: seconds from the group's last accepted event of the phase to its last first attempt.

| Run | Phase | Group | Events | Deliveries | Delivered | Dead-lettered | Unfinished | More than 1 attempt | p50 | p95 | p99 | Max | Tail (s) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control | busy | 24001 | 48002 | 48002 | 0 | 0 | 0 | 49.9 | 97.8 | 108.7 | 182.6 | 0.1 |
| 1 | test | busy | 22801 | 45602 | 45602 | 0 | 0 | 0 | 49.1 | 99 | 116.1 | 418.7 | 0 |
| 1 | test | idle | 1200 | 2400 | 2400 | 0 | 0 | 0 | 49.6 | 99.2 | 120.7 | 336.4 | 0 |
| 1 | after | busy | 24001 | 48002 | 48002 | 0 | 0 | 0 | 50.5 | 101.2 | 112.2 | 198.4 | 0 |
| 2 | control | busy | 24000 | 48000 | 48000 | 0 | 0 | 0 | 50.8 | 100.1 | 110.1 | 267.8 | 0.1 |
| 2 | test | busy | 22801 | 45602 | 45602 | 0 | 0 | 0 | 52.3 | 100.4 | 110 | 175.3 | 0.1 |
| 2 | test | idle | 1200 | 2400 | 2400 | 0 | 0 | 0 | 53.5 | 101.2 | 109.6 | 162.6 | 0.1 |
| 2 | after | busy | 24001 | 48002 | 48002 | 0 | 0 | 0 | 51.3 | 99.1 | 109.9 | 185.5 | 0 |
| 3 | control | busy | 24000 | 48000 | 48000 | 0 | 0 | 0 | 50.3 | 98.7 | 108.5 | 153.3 | 0.1 |
| 3 | test | busy | 22690 | 45380 | 45380 | 0 | 0 | 0 | 48.1 | 101.7 | 165.9 | 1102.3 | 0.1 |
| 3 | test | idle | 1201 | 2402 | 2402 | 0 | 0 | 0 | 47.7 | 102.6 | 177.1 | 1082.5 | 0 |
| 3 | after | busy | 24001 | 48002 | 48002 | 0 | 0 | 0 | 54.4 | 101.5 | 109.8 | 187.2 | 0.1 |

Ingest, by k6 stream (`POST /v1/events` response time as seen from the host, in ms).

| Run | Stream | Rate/s | Tenants | Requests | Failed rate | Dropped | p50 | p95 | p99 | Max |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control_main | 200 | 10 | 24001 | 0 | 0 | 1.5 | 5 | 10.7 | 94.2 |
| 1 | test_main | 190 | 10 | 22801 | 0 | 0 | 1.6 | 6.4 | 29.6 | 180.1 |
| 1 | after_main | 200 | 10 | 24001 | 0 | 0 | 1.6 | 5.9 | 19.8 | 82.7 |
| 1 | test_idle | 10 | 990 | 1200 | 0 | 0 | 2 | 8 | 39.3 | 230.3 |
| 2 | control_main | 200 | 10 | 24000 | 0 | 0 | 1.5 | 5.1 | 11.9 | 252 |
| 2 | test_main | 190 | 10 | 22801 | 0 | 0 | 1.6 | 5.2 | 10.3 | 71.6 |
| 2 | after_main | 200 | 10 | 24001 | 0 | 0 | 1.6 | 4.9 | 10.3 | 66.2 |
| 2 | test_idle | 10 | 990 | 1200 | 0 | 0 | 1.9 | 6.4 | 11.4 | 61.4 |
| 3 | control_main | 200 | 10 | 24000 | 0 | 0 | 1.5 | 4.8 | 9.5 | 34 |
| 3 | test_main | 190 | 10 | 22690 | 0 | 111 | 1.7 | 8 | 193.5 | 1530.6 |
| 3 | after_main | 200 | 10 | 24001 | 0 | 0 | 1.6 | 5.3 | 10.7 | 53.5 |
| 3 | test_idle | 10 | 990 | 1201 | 0 | 0 | 2 | 10.5 | 393.4 | 1185.8 |

## Over the runs: median (lowest to highest)

| Phase | Group | First attempt p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Tail (s) | Unfinished, all runs |
|---|---|---|---|---|---|---|---|
| control | busy | 50.3 (49.9 to 50.8) | 98.7 (97.8 to 100.1) | 108.7 (108.5 to 110.1) | 182.6 (153.3 to 267.8) | 0.1 (0.1 to 0.1) | 0 |
| test | busy | 49.1 (48.1 to 52.3) | 100.4 (99 to 101.7) | 116.1 (110 to 165.9) | 418.7 (175.3 to 1102.3) | 0.1 (0 to 0.1) | 0 |
| test | idle | 49.6 (47.7 to 53.5) | 101.2 (99.2 to 102.6) | 120.7 (109.6 to 177.1) | 336.4 (162.6 to 1082.5) | 0 (0 to 0.1) | 0 |
| after | busy | 51.3 (50.5 to 54.4) | 101.2 (99.1 to 101.5) | 109.9 (109.8 to 112.2) | 187.2 (185.5 to 198.4) | 0 (0 to 0.1) | 0 |

| Stream | Ingest p99 (ms) | Highest failed rate | Dropped, all runs |
|---|---|---|---|
| control_main | 10.7 (9.5 to 11.9) | 0 | 0 |
| test_idle | 39.3 (11.4 to 393.4) | 0 | 0 |
| test_main | 29.6 (10.3 to 193.5) | 0 | 111 |
| after_main | 10.7 (10.3 to 19.8) | 0 | 0 |

Ratios of accepted -> first attempt p95.

| Ratio | Run 1 | Run 2 | Run 3 | Median | Spread | Target |
|---|---|---|---|---|---|---|
| busy test / busy control | 1.01 | 1 | 1.03 | 1.01 | 1 to 1.03 |  |
| idle test / busy control | 1.01 | 1.01 | 1.04 | 1.01 | 1.01 to 1.04 |  |
| busy after / busy control | 1.03 | 0.99 | 1.03 | 1.03 | 0.99 to 1.03 |  |

Delivery latency comes from database timestamps (loadtest/scenarios.sql), so only the database clock is used.
Phases run one after the other in the same stack, so they are compared within each run, not across runs.

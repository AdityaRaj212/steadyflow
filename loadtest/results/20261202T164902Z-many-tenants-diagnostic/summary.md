# Load scenario many-tenants: 3 runs

- Started: 2026-12-02T16:49:02Z
- Commit: 22c28a0 plus the M8 working tree, copied for a diagnostic run, working tree DIAGNOSTIC: PostgreSQL logs statements over 200 ms, lock waits, autovacuum and checkpoints
- Machine: Mac16,12, Apple M4, 10 cores, 16 GB memory
- Docker engine: 4 CPUs, 7.7 GiB memory. Other containers running at the start: steadyflow-worker-2 steadyflow-api-1 steadyflow-worker-1 steadyflow-receiver-1 steadyflow-postgres-1 
- k6: k6 v2.4.0 (commit/devel, go1.27.4, darwin/arm64), on the host, reaching the API through the engine's port forwarding
- Stack: deploy/docker-compose.yml (PostgreSQL 18.7, 1 API and 2 worker containers, test receiver), application.yaml defaults, fresh database each run
- Load: 30s of warm-up (not reported), then control, test and after phases of 2m, 2m and 2m. 10 busy and 990 idle tenants exist. Control and after: the busy tenants send 200 events/s. Test: the same total, 10 events/s of it from the idle tenants in turn. 2 endpoints per tenant, both subscribed to every event, about 1 KB payloads
- Script: `loadtest/run.sh many-tenants 3`, k6 script `loadtest/scenarios.js`, delivery SQL `loadtest/scenarios.sql`

## Per run

| Run | k6 exit | Drained | Drain after k6 (s) | Most due tasks in the queue | Oldest due task, worst sample (s) |
|---|---|---|---|---|---|
| 1 | 99 | true | 0 | 53 | 0.1 |
| 2 | 99 | true | 0 | 34 | 0.1 |
| 3 | 99 | true | 0 | 36 | 0.1 |

Delivery, by phase and endpoint group. Latency is accepted -> first attempt, in ms. Tail: seconds from the group's last accepted event of the phase to its last first attempt.

| Run | Phase | Group | Events | Deliveries | Delivered | Dead-lettered | Unfinished | More than 1 attempt | p50 | p95 | p99 | Max | Tail (s) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control | busy | 23979 | 47958 | 47958 | 0 | 0 | 0 | 41 | 93 | 111.5 | 538.2 | 0.1 |
| 1 | test | busy | 22788 | 45576 | 45576 | 0 | 0 | 0 | 44 | 96.3 | 109.7 | 448 | 0.1 |
| 1 | test | idle | 1201 | 2402 | 2402 | 0 | 0 | 0 | 45.4 | 95.2 | 108.2 | 142.5 | 0.1 |
| 1 | after | busy | 24001 | 48002 | 48002 | 0 | 0 | 0 | 43.6 | 92.8 | 106.9 | 183.6 | 0 |
| 2 | control | busy | 23930 | 47860 | 47860 | 0 | 0 | 0 | 44 | 95.6 | 118.3 | 1184.6 | 0.1 |
| 2 | test | busy | 22801 | 45602 | 45602 | 0 | 0 | 0 | 42.5 | 95.4 | 131.9 | 449.1 | 0.1 |
| 2 | test | idle | 1200 | 2400 | 2400 | 0 | 0 | 0 | 40.3 | 91.2 | 120.9 | 311.9 | 0 |
| 2 | after | busy | 24000 | 48000 | 48000 | 0 | 0 | 0 | 42 | 94.2 | 108.8 | 212.5 | 0 |
| 3 | control | busy | 24000 | 48000 | 48000 | 0 | 0 | 0 | 43.5 | 94.9 | 108.5 | 309.6 | 0 |
| 3 | test | busy | 22699 | 45398 | 45398 | 0 | 0 | 0 | 49.7 | 103.2 | 184.7 | 945.9 | 0 |
| 3 | test | idle | 1200 | 2400 | 2400 | 0 | 0 | 0 | 48 | 98.9 | 150.5 | 668.6 | 0 |
| 3 | after | busy | 24000 | 48000 | 48000 | 0 | 0 | 0 | 33.9 | 81.8 | 99.6 | 243.1 | 0 |

Ingest, by k6 stream (`POST /v1/events` response time as seen from the host, in ms).

| Run | Stream | Rate/s | Tenants | Requests | Failed rate | Dropped | p50 | p95 | p99 | Max |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control_main | 200 | 10 | 23979 | 0 | 22 | 1.6 | 5.6 | 25 | 492.4 |
| 1 | test_main | 190 | 10 | 22788 | 0 | 13 | 1.6 | 5.3 | 20.1 | 389.6 |
| 1 | after_main | 200 | 10 | 24001 | 0 | 0 | 1.6 | 5.2 | 11.8 | 85.9 |
| 1 | test_idle | 10 | 990 | 1201 | 0 | 0 | 1.9 | 6.5 | 27.3 | 353.1 |
| 2 | control_main | 200 | 10 | 23930 | 0 | 71 | 1.5 | 5.6 | 92 | 1083.3 |
| 2 | test_main | 190 | 10 | 22801 | 0 | 0 | 1.7 | 9.2 | 66.2 | 291.5 |
| 2 | after_main | 200 | 10 | 24000 | 0 | 0 | 1.6 | 5.5 | 16.6 | 173.6 |
| 2 | test_idle | 10 | 990 | 1200 | 0 | 0 | 2 | 12.5 | 73.1 | 247.4 |
| 3 | control_main | 200 | 10 | 24000 | 0 | 0 | 1.6 | 4.9 | 11.3 | 235.1 |
| 3 | test_main | 190 | 10 | 22699 | 0 | 102 | 1.6 | 6.5 | 141.6 | 1023 |
| 3 | after_main | 200 | 10 | 24000 | 0 | 0 | 1.6 | 5 | 14.8 | 100.3 |
| 3 | test_idle | 10 | 990 | 1200 | 0 | 0 | 2 | 8.6 | 251.2 | 978.2 |

## Over the runs: median (lowest to highest)

| Phase | Group | First attempt p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Tail (s) | Unfinished, all runs |
|---|---|---|---|---|---|---|---|
| control | busy | 43.5 (41 to 44) | 94.9 (93 to 95.6) | 111.5 (108.5 to 118.3) | 538.2 (309.6 to 1184.6) | 0.1 (0 to 0.1) | 0 |
| test | busy | 44 (42.5 to 49.7) | 96.3 (95.4 to 103.2) | 131.9 (109.7 to 184.7) | 449.1 (448 to 945.9) | 0.1 (0 to 0.1) | 0 |
| test | idle | 45.4 (40.3 to 48) | 95.2 (91.2 to 98.9) | 120.9 (108.2 to 150.5) | 311.9 (142.5 to 668.6) | 0 (0 to 0.1) | 0 |
| after | busy | 42 (33.9 to 43.6) | 92.8 (81.8 to 94.2) | 106.9 (99.6 to 108.8) | 212.5 (183.6 to 243.1) | 0 (0 to 0) | 0 |

| Stream | Ingest p99 (ms) | Highest failed rate | Dropped, all runs |
|---|---|---|---|
| control_main | 25 (11.3 to 92) | 0 | 93 |
| test_idle | 73.1 (27.3 to 251.2) | 0 | 0 |
| test_main | 66.2 (20.1 to 141.6) | 0 | 115 |
| after_main | 14.8 (11.8 to 16.6) | 0 | 0 |

Ratios of accepted -> first attempt p95.

| Ratio | Run 1 | Run 2 | Run 3 | Median | Spread | Target |
|---|---|---|---|---|---|---|
| busy test / busy control | 1.04 | 1 | 1.09 | 1.04 | 1 to 1.09 |  |
| idle test / busy control | 1.02 | 0.95 | 1.04 | 1.02 | 0.95 to 1.04 |  |
| busy after / busy control | 1 | 0.99 | 0.86 | 0.99 | 0.86 to 1 |  |

Delivery latency comes from database timestamps (loadtest/scenarios.sql), so only the database clock is used.
Phases run one after the other in the same stack, so they are compared within each run, not across runs.

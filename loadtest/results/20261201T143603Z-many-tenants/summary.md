# Load scenario many-tenants: 3 runs

- Started: 2026-12-01T14:36:03Z
- Commit: 82c0359, working tree with uncommitted changes
- Machine: Mac16,12, Apple M4, 10 cores, 16 GB memory
- Docker engine: 4 CPUs, 7.7 GiB memory. Other containers running at the start: steadyflow-worker-2 steadyflow-api-1 steadyflow-worker-1 steadyflow-receiver-1 steadyflow-postgres-1 
- k6: k6 v2.4.0 (commit/devel, go1.27.4, darwin/arm64), on the host, reaching the API through the engine's port forwarding
- Stack: deploy/docker-compose.yml (PostgreSQL 18.7, 1 API and 2 worker containers, test receiver), application.yaml defaults, fresh database each run
- Load: 30s of warm-up (not reported), then control, test and after phases of 2m, 2m and 2m. 10 busy and 990 idle tenants exist. Control and after: the busy tenants send 200 events/s. Test: the same total, 10 events/s of it from the idle tenants in turn. 2 endpoints per tenant, both subscribed to every event, about 1 KB payloads
- Script: `loadtest/run.sh many-tenants 3`, k6 script `loadtest/scenarios.js`, delivery SQL `loadtest/scenarios.sql`

## Per run

| Run | k6 exit | Drained | Drain after k6 (s) | Most due tasks in the queue | Oldest due task, worst sample (s) |
|---|---|---|---|---|---|
| 1 | 99 | true | 0 | 40 | 0.1 |
| 2 | 0 | true | 1 | 58 | 0.1 |
| 3 | 0 | true | 0 | 178 | 0.4 |

Delivery, by phase and endpoint group. Latency is accepted -> first attempt, in ms. Tail: seconds from the group's last accepted event of the phase to its last first attempt.

| Run | Phase | Group | Events | Deliveries | Delivered | Dead-lettered | Unfinished | More than 1 attempt | p50 | p95 | p99 | Max | Tail (s) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control | busy | 23872 | 47744 | 47744 | 0 | 0 | 0 | 50.4 | 100.8 | 180.9 | 1175.9 | 0.1 |
| 1 | test | busy | 22801 | 45602 | 45602 | 0 | 0 | 0 | 51.7 | 101.1 | 112 | 174.3 | 0.1 |
| 1 | test | idle | 1201 | 2402 | 2402 | 0 | 0 | 0 | 54.5 | 98.2 | 109.7 | 175.8 | 0.1 |
| 1 | after | busy | 24000 | 48000 | 48000 | 0 | 0 | 0 | 45.3 | 99.9 | 113.3 | 187 | 0 |
| 2 | control | busy | 24001 | 48002 | 48002 | 0 | 0 | 0 | 48.2 | 99.7 | 111.6 | 199.2 | 0.1 |
| 2 | test | busy | 22801 | 45602 | 45602 | 0 | 0 | 0 | 47.5 | 99.3 | 112.6 | 204.2 | 0 |
| 2 | test | idle | 1201 | 2402 | 2402 | 0 | 0 | 0 | 46.9 | 99.4 | 113.4 | 155.2 | 0 |
| 2 | after | busy | 24001 | 48002 | 48002 | 0 | 0 | 0 | 46.2 | 97.9 | 110.8 | 196.8 | 0.1 |
| 3 | control | busy | 24001 | 48002 | 48002 | 0 | 0 | 0 | 45.5 | 97.9 | 110.6 | 179 | 0.1 |
| 3 | test | busy | 22801 | 45602 | 45602 | 0 | 0 | 0 | 48.4 | 99.2 | 112.8 | 223.4 | 0 |
| 3 | test | idle | 1201 | 2402 | 2402 | 0 | 0 | 0 | 45.1 | 95.2 | 108.3 | 194.3 | 0 |
| 3 | after | busy | 24000 | 48000 | 48000 | 0 | 0 | 0 | 40.5 | 93.3 | 108.5 | 206.7 | 0 |

Ingest, by k6 stream (`POST /v1/events` response time as seen from the host, in ms).

| Run | Stream | Rate/s | Tenants | Requests | Failed rate | Dropped | p50 | p95 | p99 | Max |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control_main | 200 | 10 | 23872 | 0 | 128 | 1.6 | 6.4 | 258.3 | 1915.4 |
| 1 | test_main | 190 | 10 | 22801 | 0 | 0 | 1.6 | 5.9 | 19.1 | 74.2 |
| 1 | after_main | 200 | 10 | 24000 | 0 | 0 | 1.6 | 6.2 | 23.8 | 90.8 |
| 1 | test_idle | 10 | 990 | 1201 | 0 | 0 | 2 | 5.9 | 16 | 78.9 |
| 2 | control_main | 200 | 10 | 24001 | 0 | 0 | 1.5 | 5.2 | 15.6 | 69.7 |
| 2 | test_main | 190 | 10 | 22801 | 0 | 0 | 1.7 | 5.9 | 18.7 | 75.1 |
| 2 | after_main | 200 | 10 | 24001 | 0 | 0 | 1.6 | 5.7 | 18.7 | 92.6 |
| 2 | test_idle | 10 | 990 | 1201 | 0 | 0 | 2 | 6.7 | 19.5 | 44.8 |
| 3 | control_main | 200 | 10 | 24001 | 0 | 0 | 1.5 | 5.2 | 17 | 91.8 |
| 3 | test_main | 190 | 10 | 22801 | 0 | 0 | 1.6 | 5.5 | 20.2 | 96.6 |
| 3 | after_main | 200 | 10 | 24000 | 0 | 0 | 1.6 | 5.3 | 19.7 | 91.6 |
| 3 | test_idle | 10 | 990 | 1201 | 0 | 0 | 1.9 | 6.8 | 22.6 | 115.9 |

## Over the runs: median (lowest to highest)

| Phase | Group | First attempt p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Tail (s) | Unfinished, all runs |
|---|---|---|---|---|---|---|---|
| control | busy | 48.2 (45.5 to 50.4) | 99.7 (97.9 to 100.8) | 111.6 (110.6 to 180.9) | 199.2 (179 to 1175.9) | 0.1 (0.1 to 0.1) | 0 |
| test | busy | 48.4 (47.5 to 51.7) | 99.3 (99.2 to 101.1) | 112.6 (112 to 112.8) | 204.2 (174.3 to 223.4) | 0 (0 to 0.1) | 0 |
| test | idle | 46.9 (45.1 to 54.5) | 98.2 (95.2 to 99.4) | 109.7 (108.3 to 113.4) | 175.8 (155.2 to 194.3) | 0 (0 to 0.1) | 0 |
| after | busy | 45.3 (40.5 to 46.2) | 97.9 (93.3 to 99.9) | 110.8 (108.5 to 113.3) | 196.8 (187 to 206.7) | 0 (0 to 0.1) | 0 |

| Stream | Ingest p99 (ms) | Highest failed rate | Dropped, all runs |
|---|---|---|---|
| control_main | 17 (15.6 to 258.3) | 0 | 128 |
| test_idle | 19.5 (16 to 22.6) | 0 | 0 |
| test_main | 19.1 (18.7 to 20.2) | 0 | 0 |
| after_main | 19.7 (18.7 to 23.8) | 0 | 0 |

Ratios of accepted -> first attempt p95.

| Ratio | Run 1 | Run 2 | Run 3 | Median | Spread | Target |
|---|---|---|---|---|---|---|
| busy test / busy control | 1 | 1 | 1.01 | 1 | 1 to 1.01 |  |
| idle test / busy control | 0.97 | 1 | 0.97 | 0.97 | 0.97 to 1 |  |
| busy after / busy control | 0.99 | 0.98 | 0.95 | 0.98 | 0.95 to 0.99 |  |

Delivery latency comes from database timestamps (loadtest/scenarios.sql), so only the database clock is used.
Phases run one after the other in the same stack, so they are compared within each run, not across runs.

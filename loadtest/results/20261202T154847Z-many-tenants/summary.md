# Load scenario many-tenants: 3 runs

- Started: 2026-12-02T15:48:47Z
- Commit: 22c28a0, working tree with uncommitted changes
- Machine: Mac16,12, Apple M4, 10 cores, 16 GB memory
- Docker engine: 4 CPUs, 7.7 GiB memory. Other containers running at the start: steadyflow-worker-2 steadyflow-api-1 steadyflow-worker-1 steadyflow-receiver-1 steadyflow-postgres-1 
- k6: k6 v2.4.0 (commit/devel, go1.27.4, darwin/arm64), on the host, reaching the API through the engine's port forwarding
- Stack: deploy/docker-compose.yml (PostgreSQL 18.7, 1 API and 2 worker containers, test receiver), application.yaml defaults, fresh database each run
- Load: 30s of warm-up (not reported), then control, test and after phases of 2m, 2m and 2m. 10 busy and 990 idle tenants exist. Control and after: the busy tenants send 200 events/s. Test: the same total, 10 events/s of it from the idle tenants in turn. 2 endpoints per tenant, both subscribed to every event, about 1 KB payloads
- Script: `loadtest/run.sh many-tenants 3`, k6 script `loadtest/scenarios.js`, delivery SQL `loadtest/scenarios.sql`

## Per run

| Run | k6 exit | Drained | Drain after k6 (s) | Most due tasks in the queue | Oldest due task, worst sample (s) |
|---|---|---|---|---|---|
| 1 | 99 | true | 1 | 388 | 1 |
| 2 | 99 | true | 0 | 2636 | 6.9 |
| 3 | 0 | true | 0 | 2453 | 6.3 |

Delivery, by phase and endpoint group. Latency is accepted -> first attempt, in ms. Tail: seconds from the group's last accepted event of the phase to its last first attempt.

| Run | Phase | Group | Events | Deliveries | Delivered | Dead-lettered | Unfinished | More than 1 attempt | p50 | p95 | p99 | Max | Tail (s) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control | busy | 24001 | 48002 | 48002 | 0 | 0 | 0 | 40.7 | 91.1 | 106 | 250.6 | 0.1 |
| 1 | test | busy | 22783 | 45566 | 45566 | 0 | 0 | 0 | 46.2 | 102.3 | 165.5 | 622.9 | 0.1 |
| 1 | test | idle | 1201 | 2402 | 2402 | 0 | 0 | 0 | 45 | 101.4 | 144.9 | 444.3 | 0 |
| 1 | after | busy | 23559 | 47118 | 47118 | 0 | 0 | 0 | 52.3 | 500.1 | 922.3 | 2155.2 | 0 |
| 2 | control | busy | 24000 | 48000 | 48000 | 0 | 0 | 0 | 39.6 | 91.8 | 108.5 | 198.3 | 0 |
| 2 | test | busy | 22801 | 45602 | 45602 | 0 | 0 | 0 | 37.1 | 89.1 | 109 | 239.3 | 0.1 |
| 2 | test | idle | 1200 | 2400 | 2400 | 0 | 0 | 0 | 35.9 | 87.5 | 109.8 | 209.6 | 0.1 |
| 2 | after | busy | 23009 | 46018 | 46018 | 0 | 0 | 0 | 66.1 | 1047.7 | 1630.4 | 3827.3 | 0 |
| 3 | control | busy | 24001 | 48002 | 48002 | 0 | 0 | 0 | 38 | 88.8 | 111.3 | 278.5 | 0 |
| 3 | test | busy | 22801 | 45602 | 45602 | 0 | 0 | 0 | 39.7 | 92.7 | 114.2 | 231.9 | 0.1 |
| 3 | test | idle | 1201 | 2402 | 2402 | 0 | 0 | 0 | 40.9 | 90.9 | 116.4 | 205.8 | 0.1 |
| 3 | after | busy | 24001 | 48002 | 48002 | 0 | 0 | 0 | 38.9 | 92.3 | 119.2 | 269.3 | 0 |

Ingest, by k6 stream (`POST /v1/events` response time as seen from the host, in ms).

| Run | Stream | Rate/s | Tenants | Requests | Failed rate | Dropped | p50 | p95 | p99 | Max |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control_main | 200 | 10 | 24001 | 0 | 0 | 1.6 | 5.6 | 14.8 | 95.1 |
| 1 | test_main | 190 | 10 | 22783 | 0 | 18 | 1.7 | 8.4 | 57.5 | 551.9 |
| 1 | after_main | 200 | 10 | 23559 | 0 | 442 | 2.3 | 581.6 | 1888 | 3860.6 |
| 1 | test_idle | 10 | 990 | 1201 | 0 | 0 | 2.1 | 9.8 | 81.7 | 596.3 |
| 2 | control_main | 200 | 10 | 24000 | 0 | 0 | 1.6 | 5.7 | 13.3 | 64.4 |
| 2 | test_main | 190 | 10 | 22801 | 0 | 0 | 1.7 | 7.1 | 21.3 | 128.3 |
| 2 | after_main | 200 | 10 | 23009 | 0 | 992 | 4.8 | 1223.5 | 3242.7 | 5621.1 |
| 2 | test_idle | 10 | 990 | 1200 | 0 | 0 | 2.1 | 9 | 22.4 | 88.1 |
| 3 | control_main | 200 | 10 | 24001 | 0 | 0 | 1.7 | 7.9 | 22.6 | 98.3 |
| 3 | test_main | 190 | 10 | 22801 | 0 | 0 | 1.7 | 7.3 | 25.6 | 171.6 |
| 3 | after_main | 200 | 10 | 24001 | 0 | 0 | 1.9 | 9.8 | 31.2 | 149 |
| 3 | test_idle | 10 | 990 | 1201 | 0 | 0 | 2 | 8.7 | 29.5 | 138.9 |

## Over the runs: median (lowest to highest)

| Phase | Group | First attempt p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Tail (s) | Unfinished, all runs |
|---|---|---|---|---|---|---|---|
| control | busy | 39.6 (38 to 40.7) | 91.1 (88.8 to 91.8) | 108.5 (106 to 111.3) | 250.6 (198.3 to 278.5) | 0 (0 to 0.1) | 0 |
| test | busy | 39.7 (37.1 to 46.2) | 92.7 (89.1 to 102.3) | 114.2 (109 to 165.5) | 239.3 (231.9 to 622.9) | 0.1 (0.1 to 0.1) | 0 |
| test | idle | 40.9 (35.9 to 45) | 90.9 (87.5 to 101.4) | 116.4 (109.8 to 144.9) | 209.6 (205.8 to 444.3) | 0.1 (0 to 0.1) | 0 |
| after | busy | 52.3 (38.9 to 66.1) | 500.1 (92.3 to 1047.7) | 922.3 (119.2 to 1630.4) | 2155.2 (269.3 to 3827.3) | 0 (0 to 0) | 0 |

| Stream | Ingest p99 (ms) | Highest failed rate | Dropped, all runs |
|---|---|---|---|
| control_main | 14.8 (13.3 to 22.6) | 0 | 0 |
| test_idle | 29.5 (22.4 to 81.7) | 0 | 0 |
| test_main | 25.6 (21.3 to 57.5) | 0 | 18 |
| after_main | 1888 (31.2 to 3242.7) | 0 | 1434 |

Ratios of accepted -> first attempt p95.

| Ratio | Run 1 | Run 2 | Run 3 | Median | Spread | Target |
|---|---|---|---|---|---|---|
| busy test / busy control | 1.12 | 0.97 | 1.04 | 1.04 | 0.97 to 1.12 |  |
| idle test / busy control | 1.11 | 0.95 | 1.02 | 1.02 | 0.95 to 1.11 |  |
| busy after / busy control | 5.49 | 11.41 | 1.04 | 5.49 | 1.04 to 11.41 |  |

Delivery latency comes from database timestamps (loadtest/scenarios.sql), so only the database clock is used.
Phases run one after the other in the same stack, so they are compared within each run, not across runs.

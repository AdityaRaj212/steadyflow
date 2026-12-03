# Load scenario noisy-tenant: 3 runs

- Started: 2026-12-02T15:27:49Z
- Commit: 22c28a0, working tree with uncommitted changes
- Machine: Mac16,12, Apple M4, 10 cores, 16 GB memory
- Docker engine: 4 CPUs, 7.7 GiB memory. Other containers running at the start: steadyflow-worker-2 steadyflow-api-1 steadyflow-worker-1 steadyflow-receiver-1 steadyflow-postgres-1 
- k6: k6 v2.4.0 (commit/devel, go1.27.4, darwin/arm64), on the host, reaching the API through the engine's port forwarding
- Stack: deploy/docker-compose.yml (PostgreSQL 18.7, 1 API and 2 worker containers, test receiver), application.yaml defaults, fresh database each run
- Load: 30s of warm-up (not reported), then control, test and after phases of 2m, 2m and 2m. 10 quiet tenants share 200 events/s throughout. In the test phase one noisy tenant also sends 10 times one quiet tenant's rate, with its ingest limit raised for it. 2 endpoints per tenant, both subscribed to every event, about 1 KB payloads
- Script: `loadtest/run.sh noisy-tenant 3`, k6 script `loadtest/scenarios.js`, delivery SQL `loadtest/scenarios.sql`

## Per run

| Run | k6 exit | Drained | Drain after k6 (s) | Most due tasks in the queue | Oldest due task, worst sample (s) |
|---|---|---|---|---|---|
| 1 | 99 | true | 0 | 733 | 1.9 |
| 2 | 99 | true | 0 | 42 | 0.2 |
| 3 | 99 | true | 0 | 2854 | 16.1 |

Delivery, by phase and endpoint group. Latency is accepted -> first attempt, in ms. Tail: seconds from the group's last accepted event of the phase to its last first attempt.

| Run | Phase | Group | Events | Deliveries | Delivered | Dead-lettered | Unfinished | More than 1 attempt | p50 | p95 | p99 | Max | Tail (s) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control | quiet | 22800 | 45600 | 45600 | 0 | 0 | 0 | 50.4 | 798.3 | 3113.6 | 6195.6 | 0 |
| 1 | test | noisy | 23977 | 47954 | 47954 | 0 | 0 | 0 | 43.4 | 159.9 | 1602.1 | 3743 | 1.7 |
| 1 | test | quiet | 23983 | 47966 | 47966 | 0 | 0 | 0 | 41.1 | 109.3 | 159.5 | 618.2 | 0 |
| 1 | after | quiet | 24000 | 48000 | 48000 | 0 | 0 | 0 | 47.2 | 94.1 | 106.8 | 215.9 | 0.1 |
| 2 | control | quiet | 24001 | 48002 | 48002 | 0 | 0 | 0 | 36.3 | 85.6 | 96.3 | 149.5 | 0.1 |
| 2 | test | noisy | 23956 | 47912 | 47912 | 0 | 0 | 0 | 39 | 110.8 | 1560.5 | 3921 | 1.7 |
| 2 | test | quiet | 23958 | 47916 | 47916 | 0 | 0 | 0 | 37.4 | 91.4 | 124.6 | 471.3 | 0 |
| 2 | after | quiet | 23756 | 47512 | 47512 | 0 | 0 | 0 | 43.9 | 179.9 | 1340.8 | 2160 | 0 |
| 3 | control | quiet | 24001 | 48002 | 48002 | 0 | 0 | 0 | 45.3 | 92.8 | 105.4 | 145.3 | 0.1 |
| 3 | test | noisy | 20694 | 41388 | 41388 | 0 | 0 | 0 | 47.8 | 15634.5 | 17276.6 | 29683.4 | 16.6 |
| 3 | test | quiet | 20708 | 41416 | 41416 | 0 | 0 | 0 | 45.4 | 344 | 725 | 2483.6 | 0.7 |
| 3 | after | quiet | 23159 | 46318 | 46318 | 0 | 0 | 0 | 55.7 | 1319.7 | 2405.8 | 4359.5 | 0 |

Ingest, by k6 stream (`POST /v1/events` response time as seen from the host, in ms).

| Run | Stream | Rate/s | Tenants | Requests | Failed rate | Dropped | p50 | p95 | p99 | Max |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control_main | 200 | 10 | 22801 | 0.00004385772553835358 | 1200 | 1.8 | 1067.2 | 4098.6 | 8691.2 |
| 1 | test_main | 200 | 10 | 23983 | 0 | 18 | 3.1 | 27.4 | 113.5 | 785.5 |
| 1 | after_main | 200 | 10 | 24000 | 0 | 0 | 1.6 | 5.3 | 10.3 | 78.4 |
| 1 | test_noisy | 200 | 1 | 23977 | 0 | 24 | 3.1 | 29.1 | 116.6 | 826.5 |
| 2 | control_main | 200 | 10 | 24001 | 0 | 0 | 1.5 | 4.2 | 7.1 | 42.4 |
| 2 | test_main | 200 | 10 | 23958 | 0 | 43 | 1.7 | 8.6 | 106.2 | 966.5 |
| 2 | after_main | 200 | 10 | 23756 | 0 | 245 | 1.8 | 29.6 | 1248.4 | 2347.6 |
| 2 | test_noisy | 200 | 1 | 23956 | 0 | 45 | 1.7 | 8.7 | 116.2 | 893 |
| 3 | control_main | 200 | 10 | 24001 | 0 | 0 | 1.5 | 4.5 | 7.5 | 48.1 |
| 3 | test_main | 200 | 10 | 20708 | 0 | 3292 | 2.7 | 3139.5 | 5005.7 | 8100.9 |
| 3 | after_main | 200 | 10 | 23159 | 0 | 842 | 4.9 | 1123.3 | 3463.8 | 5894.5 |
| 3 | test_noisy | 200 | 1 | 20694 | 0 | 3307 | 2.7 | 3174.4 | 5020.5 | 7818.8 |

## Over the runs: median (lowest to highest)

| Phase | Group | First attempt p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Tail (s) | Unfinished, all runs |
|---|---|---|---|---|---|---|---|
| control | quiet | 45.3 (36.3 to 50.4) | 92.8 (85.6 to 798.3) | 105.4 (96.3 to 3113.6) | 149.5 (145.3 to 6195.6) | 0.1 (0 to 0.1) | 0 |
| test | noisy | 43.4 (39 to 47.8) | 159.9 (110.8 to 15634.5) | 1602.1 (1560.5 to 17276.6) | 3921 (3743 to 29683.4) | 1.7 (1.7 to 16.6) | 0 |
| test | quiet | 41.1 (37.4 to 45.4) | 109.3 (91.4 to 344) | 159.5 (124.6 to 725) | 618.2 (471.3 to 2483.6) | 0 (0 to 0.7) | 0 |
| after | quiet | 47.2 (43.9 to 55.7) | 179.9 (94.1 to 1319.7) | 1340.8 (106.8 to 2405.8) | 2160 (215.9 to 4359.5) | 0 (0 to 0.1) | 0 |

| Stream | Ingest p99 (ms) | Highest failed rate | Dropped, all runs |
|---|---|---|---|
| control_main | 7.5 (7.1 to 4098.6) | 0.00004385772553835358 | 1200 |
| test_main | 113.5 (106.2 to 5005.7) | 0 | 3353 |
| test_noisy | 116.6 (116.2 to 5020.5) | 0 | 3376 |
| after_main | 1248.4 (10.3 to 3463.8) | 0 | 1087 |

Ratios of accepted -> first attempt p95.

| Ratio | Run 1 | Run 2 | Run 3 | Median | Spread | Target |
|---|---|---|---|---|---|---|
| quiet test / quiet control | 0.14 | 1.07 | 3.71 | 1.07 | 0.14 to 3.71 | at most 2, once F-14 is built (not yet) |
| quiet after / quiet control | 0.12 | 2.1 | 14.22 | 2.1 | 0.12 to 14.22 |  |
| noisy test / quiet control | 0.2 | 1.29 | 168.48 | 1.29 | 0.2 to 168.48 |  |

Delivery latency comes from database timestamps (loadtest/scenarios.sql), so only the database clock is used.
Phases run one after the other in the same stack, so they are compared within each run, not across runs.

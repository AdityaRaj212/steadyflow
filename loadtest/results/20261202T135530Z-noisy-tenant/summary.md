# Load scenario noisy-tenant: 3 runs

- Started: 2026-12-02T13:55:31Z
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
| 1 | 99 | true | 0 | 598 | 1 |
| 2 | 99 | true | 0 | 260 | 0.7 |
| 3 | 99 | true | 1 | 127 | 0.4 |

Delivery, by phase and endpoint group. Latency is accepted -> first attempt, in ms. Tail: seconds from the group's last accepted event of the phase to its last first attempt.

| Run | Phase | Group | Events | Deliveries | Delivered | Dead-lettered | Unfinished | More than 1 attempt | p50 | p95 | p99 | Max | Tail (s) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control | quiet | 23914 | 47828 | 47828 | 0 | 0 | 0 | 49.4 | 125.7 | 685.2 | 1172.7 | 0.1 |
| 1 | test | noisy | 23958 | 47916 | 47916 | 0 | 0 | 0 | 48.3 | 536.1 | 1218.2 | 4115.5 | 0.1 |
| 1 | test | quiet | 23958 | 47916 | 47916 | 0 | 0 | 0 | 47.3 | 446.8 | 1173.2 | 1340.7 | 0.1 |
| 1 | after | quiet | 24000 | 48000 | 48000 | 0 | 0 | 0 | 44.3 | 95.4 | 109.1 | 192.1 | 0 |
| 2 | control | quiet | 24001 | 48002 | 48002 | 0 | 0 | 0 | 48.1 | 97.9 | 108.7 | 153.2 | 0 |
| 2 | test | noisy | 23554 | 47108 | 47108 | 0 | 0 | 0 | 52.2 | 949.5 | 1419.5 | 5147.1 | 2.2 |
| 2 | test | quiet | 23547 | 47094 | 47094 | 0 | 0 | 0 | 50.8 | 837.2 | 1174.6 | 3403.3 | 0.7 |
| 2 | after | quiet | 23936 | 47872 | 47872 | 0 | 0 | 0 | 45.8 | 119.8 | 422.4 | 1214.9 | 0 |
| 3 | control | quiet | 24001 | 48002 | 48002 | 0 | 0 | 0 | 39 | 90.6 | 105.8 | 184.1 | 0 |
| 3 | test | noisy | 23995 | 47990 | 47990 | 0 | 0 | 0 | 48.2 | 167.9 | 437.4 | 3473.3 | 0.8 |
| 3 | test | quiet | 23997 | 47994 | 47994 | 0 | 0 | 0 | 47 | 140.6 | 267 | 443.5 | 0.2 |
| 3 | after | quiet | 23462 | 46924 | 46924 | 0 | 0 | 0 | 55 | 274.4 | 522.4 | 3325.9 | 0.1 |

Ingest, by k6 stream (`POST /v1/events` response time as seen from the host, in ms).

| Run | Stream | Rate/s | Tenants | Requests | Failed rate | Dropped | p50 | p95 | p99 | Max |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control_main | 200 | 10 | 23914 | 0 | 87 | 1.7 | 38.6 | 448.6 | 1532.3 |
| 1 | test_main | 200 | 10 | 23958 | 0 | 43 | 2.9 | 59.9 | 330 | 923.5 |
| 1 | after_main | 200 | 10 | 24000 | 0 | 0 | 1.8 | 6.3 | 13.6 | 64.5 |
| 1 | test_noisy | 200 | 1 | 23958 | 0 | 43 | 2.9 | 66.4 | 329.4 | 1052.4 |
| 2 | control_main | 200 | 10 | 24001 | 0 | 0 | 1.5 | 4.7 | 8.6 | 45.4 |
| 2 | test_main | 200 | 10 | 23547 | 0 | 454 | 2.7 | 822.1 | 2249.8 | 4443.5 |
| 2 | after_main | 200 | 10 | 23936 | 0 | 65 | 2.2 | 29.8 | 318.8 | 1180.5 |
| 2 | test_noisy | 200 | 1 | 23557 | 0.00012735068132614508 | 444 | 2.7 | 831.6 | 2242.5 | 4801.5 |
| 3 | control_main | 200 | 10 | 24001 | 0 | 0 | 1.6 | 5.6 | 14.5 | 86.9 |
| 3 | test_main | 200 | 10 | 23997 | 0 | 4 | 2.8 | 37.1 | 131.1 | 414.7 |
| 3 | after_main | 200 | 10 | 23462 | 0 | 538 | 3.2 | 156.5 | 1776.3 | 4274.3 |
| 3 | test_noisy | 200 | 1 | 23995 | 0 | 5 | 2.8 | 37.9 | 140.2 | 408.2 |

## Over the runs: median (lowest to highest)

| Phase | Group | First attempt p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Tail (s) | Unfinished, all runs |
|---|---|---|---|---|---|---|---|
| control | quiet | 48.1 (39 to 49.4) | 97.9 (90.6 to 125.7) | 108.7 (105.8 to 685.2) | 184.1 (153.2 to 1172.7) | 0 (0 to 0.1) | 0 |
| test | noisy | 48.3 (48.2 to 52.2) | 536.1 (167.9 to 949.5) | 1218.2 (437.4 to 1419.5) | 4115.5 (3473.3 to 5147.1) | 0.8 (0.1 to 2.2) | 0 |
| test | quiet | 47.3 (47 to 50.8) | 446.8 (140.6 to 837.2) | 1173.2 (267 to 1174.6) | 1340.7 (443.5 to 3403.3) | 0.2 (0.1 to 0.7) | 0 |
| after | quiet | 45.8 (44.3 to 55) | 119.8 (95.4 to 274.4) | 422.4 (109.1 to 522.4) | 1214.9 (192.1 to 3325.9) | 0 (0 to 0.1) | 0 |

| Stream | Ingest p99 (ms) | Highest failed rate | Dropped, all runs |
|---|---|---|---|
| control_main | 14.5 (8.6 to 448.6) | 0 | 87 |
| test_main | 330 (131.1 to 2249.8) | 0 | 501 |
| test_noisy | 329.4 (140.2 to 2242.5) | 0.00012735068132614508 | 492 |
| after_main | 318.8 (13.6 to 1776.3) | 0 | 603 |

Ratios of accepted -> first attempt p95.

| Ratio | Run 1 | Run 2 | Run 3 | Median | Spread | Target |
|---|---|---|---|---|---|---|
| quiet test / quiet control | 3.55 | 8.55 | 1.55 | 3.55 | 1.55 to 8.55 | at most 2, once F-14 is built (not yet) |
| quiet after / quiet control | 0.76 | 1.22 | 3.03 | 1.22 | 0.76 to 3.03 |  |
| noisy test / quiet control | 4.26 | 9.7 | 1.85 | 4.26 | 1.85 to 9.7 |  |

Delivery latency comes from database timestamps (loadtest/scenarios.sql), so only the database clock is used.
Phases run one after the other in the same stack, so they are compared within each run, not across runs.

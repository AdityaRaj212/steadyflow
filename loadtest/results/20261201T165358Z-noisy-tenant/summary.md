# Load scenario noisy-tenant: 3 runs

- Started: 2026-12-01T16:53:58Z
- Commit: 82c0359, working tree with uncommitted changes
- Machine: Mac16,12, Apple M4, 10 cores, 16 GB memory
- Docker engine: 4 CPUs, 7.7 GiB memory. Other containers running at the start: steadyflow-worker-2 steadyflow-api-1 steadyflow-worker-1 steadyflow-receiver-1 steadyflow-postgres-1 
- k6: k6 v2.4.0 (commit/devel, go1.27.4, darwin/arm64), on the host, reaching the API through the engine's port forwarding
- Stack: deploy/docker-compose.yml (PostgreSQL 18.7, 1 API and 2 worker containers, test receiver), application.yaml defaults, fresh database each run
- Load: 30s of warm-up (not reported), then control, test and after phases of 2m, 30s and 2m. 10 quiet tenants share 200 events/s throughout. In the test phase one noisy tenant also sends 25 times one quiet tenant's rate, with its ingest limit raised for it. 2 endpoints per tenant, both subscribed to every event, about 1 KB payloads
- Script: `loadtest/run.sh noisy-tenant 3`, k6 script `loadtest/scenarios.js`, delivery SQL `loadtest/scenarios.sql`

## Per run

| Run | k6 exit | Drained | Drain after k6 (s) | Most due tasks in the queue | Oldest due task, worst sample (s) |
|---|---|---|---|---|---|
| 1 | 99 | true | 0 | 10170 | 8.2 |
| 2 | 99 | true | 0 | 7561 | 5.8 |
| 3 | 99 | true | 1 | 5726 | 4.6 |

Delivery, by phase and endpoint group. Latency is accepted -> first attempt, in ms. Tail: seconds from the group's last accepted event of the phase to its last first attempt.

| Run | Phase | Group | Events | Deliveries | Delivered | Dead-lettered | Unfinished | More than 1 attempt | p50 | p95 | p99 | Max | Tail (s) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control | quiet | 23986 | 47972 | 47972 | 0 | 0 | 0 | 45.2 | 102.1 | 178.3 | 430.6 | 0.2 |
| 1 | test | noisy | 14798 | 29596 | 29596 | 0 | 0 | 0 | 4961.5 | 8513.7 | 15621.7 | 27774.7 | 12.3 |
| 1 | test | quiet | 5950 | 11900 | 11900 | 0 | 0 | 0 | 4815.2 | 8323.9 | 8536.7 | 8620.2 | 8.5 |
| 1 | after | quiet | 23996 | 47992 | 47992 | 0 | 0 | 0 | 50.5 | 4913.3 | 8067.1 | 8580 | 0.1 |
| 2 | control | quiet | 24001 | 48002 | 48002 | 0 | 0 | 0 | 46.7 | 99.5 | 113.8 | 189 | 0.1 |
| 2 | test | noisy | 14948 | 29896 | 29896 | 0 | 0 | 0 | 3537.8 | 6094.3 | 11981.5 | 22359 | 9.1 |
| 2 | test | quiet | 6001 | 12002 | 12002 | 0 | 0 | 0 | 3437.7 | 5921.7 | 6079.4 | 6147.1 | 6.1 |
| 2 | after | quiet | 23981 | 47962 | 47962 | 0 | 0 | 0 | 46.5 | 2418.2 | 5449 | 6135.1 | 0 |
| 3 | control | quiet | 22854 | 45708 | 45708 | 0 | 0 | 0 | 56.8 | 237.3 | 768.2 | 5144.8 | 0.1 |
| 3 | test | noisy | 14948 | 29896 | 29896 | 0 | 0 | 0 | 2530.8 | 4822.1 | 7830.6 | 18003.3 | 7.2 |
| 3 | test | quiet | 6000 | 12000 | 12000 | 0 | 0 | 0 | 2493.3 | 4775.6 | 4953 | 5015.4 | 5 |
| 3 | after | quiet | 24001 | 48002 | 48002 | 0 | 0 | 0 | 54 | 1053.8 | 4226.9 | 5017.1 | 0.1 |

Ingest, by k6 stream (`POST /v1/events` response time as seen from the host, in ms).

| Run | Stream | Rate/s | Tenants | Requests | Failed rate | Dropped | p50 | p95 | p99 | Max |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control_main | 200 | 10 | 23986 | 0 | 14 | 1.5 | 11.8 | 161 | 399.6 |
| 1 | test_main | 200 | 10 | 5950 | 0 | 50 | 29.5 | 469.6 | 683.1 | 1273.1 |
| 1 | after_main | 200 | 10 | 23996 | 0 | 5 | 1.9 | 12.4 | 70 | 377.2 |
| 1 | test_noisy | 500 | 1 | 14798 | 0 | 203 | 31.2 | 459.6 | 694.5 | 1449.1 |
| 2 | control_main | 200 | 10 | 24001 | 0 | 0 | 1.6 | 5.5 | 20.7 | 80.5 |
| 2 | test_main | 200 | 10 | 6001 | 0 | 0 | 4.9 | 96.3 | 183.7 | 364.8 |
| 2 | after_main | 200 | 10 | 23981 | 0 | 20 | 1.7 | 8 | 48.3 | 582.4 |
| 2 | test_noisy | 500 | 1 | 14948 | 0 | 53 | 4.9 | 99.9 | 199 | 424.7 |
| 3 | control_main | 200 | 10 | 22883 | 0.0012673163483808941 | 1117 | 1.5 | 514.7 | 3667 | 7923.1 |
| 3 | test_main | 200 | 10 | 6000 | 0 | 0 | 5.4 | 73.9 | 163.6 | 437.5 |
| 3 | after_main | 200 | 10 | 24001 | 0 | 0 | 1.6 | 6.5 | 24.3 | 184.5 |
| 3 | test_noisy | 500 | 1 | 14948 | 0 | 53 | 5.4 | 74.8 | 163.2 | 419.6 |

## Over the runs: median (lowest to highest)

| Phase | Group | First attempt p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Tail (s) | Unfinished, all runs |
|---|---|---|---|---|---|---|---|
| control | quiet | 46.7 (45.2 to 56.8) | 102.1 (99.5 to 237.3) | 178.3 (113.8 to 768.2) | 430.6 (189 to 5144.8) | 0.1 (0.1 to 0.2) | 0 |
| test | noisy | 3537.8 (2530.8 to 4961.5) | 6094.3 (4822.1 to 8513.7) | 11981.5 (7830.6 to 15621.7) | 22359 (18003.3 to 27774.7) | 9.1 (7.2 to 12.3) | 0 |
| test | quiet | 3437.7 (2493.3 to 4815.2) | 5921.7 (4775.6 to 8323.9) | 6079.4 (4953 to 8536.7) | 6147.1 (5015.4 to 8620.2) | 6.1 (5 to 8.5) | 0 |
| after | quiet | 50.5 (46.5 to 54) | 2418.2 (1053.8 to 4913.3) | 5449 (4226.9 to 8067.1) | 6135.1 (5017.1 to 8580) | 0.1 (0 to 0.1) | 0 |

| Stream | Ingest p99 (ms) | Highest failed rate | Dropped, all runs |
|---|---|---|---|
| control_main | 161 (20.7 to 3667) | 0.0012673163483808941 | 1131 |
| test_main | 183.7 (163.6 to 683.1) | 0 | 50 |
| test_noisy | 199 (163.2 to 694.5) | 0 | 309 |
| after_main | 48.3 (24.3 to 70) | 0 | 25 |

Ratios of accepted -> first attempt p95.

| Ratio | Run 1 | Run 2 | Run 3 | Median | Spread | Target |
|---|---|---|---|---|---|---|
| quiet test / quiet control | 81.53 | 59.51 | 20.12 | 59.51 | 20.12 to 81.53 | at most 2, once F-14 is built (not yet) |
| quiet after / quiet control | 48.12 | 24.3 | 4.44 | 24.3 | 4.44 to 48.12 |  |
| noisy test / quiet control | 83.39 | 61.25 | 20.32 | 61.25 | 20.32 to 83.39 |  |

Delivery latency comes from database timestamps (loadtest/scenarios.sql), so only the database clock is used.
Phases run one after the other in the same stack, so they are compared within each run, not across runs.

# Load scenario noisy-tenant: 3 runs

- Started: 2026-12-01T13:53:38Z
- Commit: 82c0359, working tree with uncommitted changes
- Machine: Mac16,12, Apple M4, 10 cores, 16 GB memory
- Docker engine: 4 CPUs, 7.7 GiB memory. Other containers running at the start: steadyflow-worker-2 steadyflow-api-1 steadyflow-worker-1 steadyflow-receiver-1 steadyflow-postgres-1 
- k6: k6 v2.4.0 (commit/devel, go1.27.4, darwin/arm64), on the host, reaching the API through the engine's port forwarding
- Stack: deploy/docker-compose.yml (PostgreSQL 18.7, 1 API and 2 worker containers, test receiver), application.yaml defaults, fresh database each run
- Load: 30s of warm-up (not reported), then control, test and after phases of 2m, 2m and 2m. 10 quiet tenants share 200 events/s throughout. In the test phase one noisy tenant also sends 10 times one quiet tenant's rate, with its ingest limit raised for it. 2 endpoints per tenant, both subscribed to every event, about 1 KB payloads
- Script: `loadtest/run.sh noisy-tenant 3`, k6 script `loadtest/scenarios.js`, delivery SQL `loadtest/scenarios.sql`

## Per run

| Run | k6 exit | Drained | Drain after k6 (s) | Most due tasks in the queue | Oldest due task, worst sample (s) |
|---|---|---|---|---|---|
| 1 | 99 | true | 0 | 228 | 0.1 |
| 2 | 99 | true | 0 | 1316 | 1.5 |
| 3 | 99 | true | 0 | 1175 | 2.9 |

Delivery, by phase and endpoint group. Latency is accepted -> first attempt, in ms. Tail: seconds from the group's last accepted event of the phase to its last first attempt.

| Run | Phase | Group | Events | Deliveries | Delivered | Dead-lettered | Unfinished | More than 1 attempt | p50 | p95 | p99 | Max | Tail (s) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control | quiet | 24000 | 48000 | 48000 | 0 | 0 | 0 | 49.5 | 97.5 | 107.7 | 159.1 | 0 |
| 1 | test | noisy | 23961 | 47922 | 47922 | 0 | 0 | 0 | 40.6 | 112.4 | 259.9 | 2914.6 | 1.8 |
| 1 | test | quiet | 23963 | 47926 | 47926 | 0 | 0 | 0 | 40.7 | 106.3 | 210.9 | 653.1 | 0.1 |
| 1 | after | quiet | 24000 | 48000 | 48000 | 0 | 0 | 0 | 46.1 | 98.2 | 113.6 | 284.7 | 0 |
| 2 | control | quiet | 23905 | 47810 | 47810 | 0 | 0 | 0 | 54.7 | 102.8 | 144.2 | 2883.3 | 0.4 |
| 2 | test | noisy | 23310 | 46620 | 46620 | 0 | 0 | 0 | 102 | 1567.5 | 2319.9 | 6924.2 | 3.2 |
| 2 | test | quiet | 23345 | 46690 | 46690 | 0 | 0 | 0 | 100.6 | 1542.1 | 2244 | 3011.7 | 1.4 |
| 2 | after | quiet | 23792 | 47584 | 47584 | 0 | 0 | 0 | 45.1 | 289.2 | 1477.6 | 1869.2 | 0 |
| 3 | control | quiet | 24001 | 48002 | 48002 | 0 | 0 | 0 | 42.3 | 95.6 | 108.3 | 237.8 | 0 |
| 3 | test | noisy | 23926 | 47852 | 47852 | 0 | 0 | 0 | 43.9 | 126.1 | 313.8 | 2520.9 | 0 |
| 3 | test | quiet | 23925 | 47850 | 47850 | 0 | 0 | 0 | 43.9 | 119 | 264.4 | 1078.4 | 0.1 |
| 3 | after | quiet | 23964 | 47928 | 47928 | 0 | 0 | 0 | 49.1 | 109.6 | 503.3 | 1053.6 | 0 |

Ingest, by k6 stream (`POST /v1/events` response time as seen from the host, in ms).

| Run | Stream | Rate/s | Tenants | Requests | Failed rate | Dropped | p50 | p95 | p99 | Max |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control_main | 200 | 10 | 24000 | 0 | 0 | 1.5 | 4.8 | 8.6 | 33.9 |
| 1 | test_main | 200 | 10 | 23963 | 0 | 37 | 2 | 14 | 117.4 | 861.5 |
| 1 | after_main | 200 | 10 | 24000 | 0 | 0 | 1.7 | 7 | 22.5 | 99.8 |
| 1 | test_noisy | 200 | 1 | 23961 | 0 | 39 | 2 | 14.4 | 129.9 | 770.4 |
| 2 | control_main | 200 | 10 | 23905 | 0 | 95 | 1.6 | 6.4 | 51.6 | 4990.6 |
| 2 | test_main | 200 | 10 | 23345 | 0 | 656 | 10.6 | 1454.9 | 2943.3 | 4441.6 |
| 2 | after_main | 200 | 10 | 23792 | 0 | 208 | 3.2 | 38.8 | 845.9 | 3175.3 |
| 2 | test_noisy | 200 | 1 | 23310 | 0 | 690 | 10.6 | 1459.2 | 2948.5 | 4883.9 |
| 3 | control_main | 200 | 10 | 24001 | 0 | 0 | 1.5 | 5.2 | 11.3 | 224.2 |
| 3 | test_main | 200 | 10 | 23925 | 0 | 76 | 2.2 | 19.3 | 178.4 | 1293.4 |
| 3 | after_main | 200 | 10 | 23964 | 0 | 36 | 2 | 15.8 | 215.7 | 1059.4 |
| 3 | test_noisy | 200 | 1 | 23926 | 0 | 75 | 2.2 | 20.1 | 190.6 | 1299.2 |

## Over the runs: median (lowest to highest)

| Phase | Group | First attempt p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Tail (s) | Unfinished, all runs |
|---|---|---|---|---|---|---|---|
| control | quiet | 49.5 (42.3 to 54.7) | 97.5 (95.6 to 102.8) | 108.3 (107.7 to 144.2) | 237.8 (159.1 to 2883.3) | 0 (0 to 0.4) | 0 |
| test | noisy | 43.9 (40.6 to 102) | 126.1 (112.4 to 1567.5) | 313.8 (259.9 to 2319.9) | 2914.6 (2520.9 to 6924.2) | 1.8 (0 to 3.2) | 0 |
| test | quiet | 43.9 (40.7 to 100.6) | 119 (106.3 to 1542.1) | 264.4 (210.9 to 2244) | 1078.4 (653.1 to 3011.7) | 0.1 (0.1 to 1.4) | 0 |
| after | quiet | 46.1 (45.1 to 49.1) | 109.6 (98.2 to 289.2) | 503.3 (113.6 to 1477.6) | 1053.6 (284.7 to 1869.2) | 0 (0 to 0) | 0 |

| Stream | Ingest p99 (ms) | Highest failed rate | Dropped, all runs |
|---|---|---|---|
| control_main | 11.3 (8.6 to 51.6) | 0 | 95 |
| test_main | 178.4 (117.4 to 2943.3) | 0 | 769 |
| test_noisy | 190.6 (129.9 to 2948.5) | 0 | 804 |
| after_main | 215.7 (22.5 to 845.9) | 0 | 244 |

Ratios of accepted -> first attempt p95.

| Ratio | Run 1 | Run 2 | Run 3 | Median | Spread | Target |
|---|---|---|---|---|---|---|
| quiet test / quiet control | 1.09 | 15 | 1.24 | 1.24 | 1.09 to 15 | at most 2, once F-14 is built (not yet) |
| quiet after / quiet control | 1.01 | 2.81 | 1.15 | 1.15 | 1.01 to 2.81 |  |
| noisy test / quiet control | 1.15 | 15.25 | 1.32 | 1.32 | 1.15 to 15.25 |  |

Delivery latency comes from database timestamps (loadtest/scenarios.sql), so only the database clock is used.
Phases run one after the other in the same stack, so they are compared within each run, not across runs.

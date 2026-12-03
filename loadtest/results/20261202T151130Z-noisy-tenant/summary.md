# Load scenario noisy-tenant: 3 runs

- Started: 2026-12-02T15:11:31Z
- Commit: 22c28a0, working tree with uncommitted changes
- Machine: Mac16,12, Apple M4, 10 cores, 16 GB memory
- Docker engine: 4 CPUs, 7.7 GiB memory. Other containers running at the start: testcontainers-ryuk-57ae1dce-7610-4132-bbda-4c04d0ddb6e5 steadyflow-worker-2 steadyflow-api-1 steadyflow-worker-1 steadyflow-receiver-1 steadyflow-postgres-1 
- k6: k6 v2.4.0 (commit/devel, go1.27.4, darwin/arm64), on the host, reaching the API through the engine's port forwarding
- Stack: deploy/docker-compose.yml (PostgreSQL 18.7, 1 API and 2 worker containers, test receiver), application.yaml defaults, fresh database each run
- Load: 30s of warm-up (not reported), then control, test and after phases of 2m, 30s and 2m. 10 quiet tenants share 200 events/s throughout. In the test phase one noisy tenant also sends 25 times one quiet tenant's rate, with its ingest limit raised for it. 2 endpoints per tenant, both subscribed to every event, about 1 KB payloads
- Script: `loadtest/run.sh noisy-tenant 3`, k6 script `loadtest/scenarios.js`, delivery SQL `loadtest/scenarios.sql`

## Per run

| Run | k6 exit | Drained | Drain after k6 (s) | Most due tasks in the queue | Oldest due task, worst sample (s) |
|---|---|---|---|---|---|
| 1 | 99 | true | 0 | 1205 | 1.5 |
| 2 | 99 | true | 0 | 265 | 0.2 |
| 3 | 99 | true | 0 | 798 | 1.7 |

Delivery, by phase and endpoint group. Latency is accepted -> first attempt, in ms. Tail: seconds from the group's last accepted event of the phase to its last first attempt.

| Run | Phase | Group | Events | Deliveries | Delivered | Dead-lettered | Unfinished | More than 1 attempt | p50 | p95 | p99 | Max | Tail (s) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control | quiet | 24001 | 48002 | 48002 | 0 | 0 | 0 | 43.8 | 94.1 | 106.7 | 161.3 | 0.1 |
| 1 | test | noisy | 14857 | 29714 | 29714 | 0 | 0 | 0 | 250.8 | 2100.3 | 3814 | 9031 | 3.5 |
| 1 | test | quiet | 5973 | 11946 | 11946 | 0 | 0 | 0 | 56.5 | 131.3 | 196.4 | 378.6 | 0.1 |
| 1 | after | quiet | 24001 | 48002 | 48002 | 0 | 0 | 0 | 44.2 | 93.9 | 109.3 | 257.7 | 0.1 |
| 2 | control | quiet | 24001 | 48002 | 48002 | 0 | 0 | 0 | 41 | 92.4 | 105.8 | 156.5 | 0 |
| 2 | test | noisy | 14936 | 29872 | 29872 | 0 | 0 | 0 | 162 | 2167.2 | 3694.7 | 9997.6 | 2.3 |
| 2 | test | quiet | 5997 | 11994 | 11994 | 0 | 0 | 0 | 48.3 | 106 | 147.7 | 289.9 | 0.1 |
| 2 | after | quiet | 24001 | 48002 | 48002 | 0 | 0 | 0 | 40.6 | 90.5 | 104.7 | 149.2 | 0.1 |
| 3 | control | quiet | 24001 | 48002 | 48002 | 0 | 0 | 0 | 42.1 | 91.6 | 103.8 | 188 | 0.2 |
| 3 | test | noisy | 14404 | 28808 | 28808 | 0 | 0 | 0 | 373.3 | 2700.5 | 4395.5 | 9671.5 | 3.2 |
| 3 | test | quiet | 5795 | 11590 | 11590 | 0 | 0 | 0 | 53.9 | 128.5 | 182.4 | 1125.4 | 0.2 |
| 3 | after | quiet | 23927 | 47854 | 47854 | 0 | 0 | 0 | 37.3 | 87.3 | 108.2 | 304.6 | 0 |

Ingest, by k6 stream (`POST /v1/events` response time as seen from the host, in ms).

| Run | Stream | Rate/s | Tenants | Requests | Failed rate | Dropped | p50 | p95 | p99 | Max |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control_main | 200 | 10 | 24001 | 0 | 0 | 1.5 | 4.5 | 10.6 | 99.4 |
| 1 | test_main | 200 | 10 | 5973 | 0 | 28 | 14.9 | 320.9 | 556.2 | 1034.2 |
| 1 | after_main | 200 | 10 | 24001 | 0 | 0 | 1.7 | 6.8 | 41.3 | 249.1 |
| 1 | test_noisy | 500 | 1 | 14857 | 0 | 143 | 16 | 322.3 | 568 | 1189.5 |
| 2 | control_main | 200 | 10 | 24001 | 0 | 0 | 1.5 | 4.2 | 7.1 | 55.4 |
| 2 | test_main | 200 | 10 | 5997 | 0 | 3 | 9.6 | 89.3 | 237.8 | 627.8 |
| 2 | after_main | 200 | 10 | 24001 | 0 | 0 | 1.6 | 5.1 | 10.7 | 63.7 |
| 2 | test_noisy | 500 | 1 | 14936 | 0 | 65 | 9.9 | 88 | 248.6 | 616.4 |
| 3 | control_main | 200 | 10 | 24001 | 0 | 0 | 1.5 | 4.4 | 8.4 | 67.3 |
| 3 | test_main | 200 | 10 | 5795 | 0 | 205 | 12.6 | 1321.5 | 1771.1 | 2266.2 |
| 3 | after_main | 200 | 10 | 23929 | 0.00008358059258640144 | 72 | 2.3 | 8.6 | 60.1 | 1445.2 |
| 3 | test_noisy | 500 | 1 | 14406 | 0.00013883104262113008 | 594 | 13 | 1323.6 | 1779 | 2496.8 |

## Over the runs: median (lowest to highest)

| Phase | Group | First attempt p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Tail (s) | Unfinished, all runs |
|---|---|---|---|---|---|---|---|
| control | quiet | 42.1 (41 to 43.8) | 92.4 (91.6 to 94.1) | 105.8 (103.8 to 106.7) | 161.3 (156.5 to 188) | 0.1 (0 to 0.2) | 0 |
| test | noisy | 250.8 (162 to 373.3) | 2167.2 (2100.3 to 2700.5) | 3814 (3694.7 to 4395.5) | 9671.5 (9031 to 9997.6) | 3.2 (2.3 to 3.5) | 0 |
| test | quiet | 53.9 (48.3 to 56.5) | 128.5 (106 to 131.3) | 182.4 (147.7 to 196.4) | 378.6 (289.9 to 1125.4) | 0.1 (0.1 to 0.2) | 0 |
| after | quiet | 40.6 (37.3 to 44.2) | 90.5 (87.3 to 93.9) | 108.2 (104.7 to 109.3) | 257.7 (149.2 to 304.6) | 0.1 (0 to 0.1) | 0 |

| Stream | Ingest p99 (ms) | Highest failed rate | Dropped, all runs |
|---|---|---|---|
| control_main | 8.4 (7.1 to 10.6) | 0 | 0 |
| test_main | 556.2 (237.8 to 1771.1) | 0 | 236 |
| test_noisy | 568 (248.6 to 1779) | 0.00013883104262113008 | 802 |
| after_main | 41.3 (10.7 to 60.1) | 0.00008358059258640144 | 72 |

Ratios of accepted -> first attempt p95.

| Ratio | Run 1 | Run 2 | Run 3 | Median | Spread | Target |
|---|---|---|---|---|---|---|
| quiet test / quiet control | 1.4 | 1.15 | 1.4 | 1.4 | 1.15 to 1.4 | at most 2, once F-14 is built (not yet) |
| quiet after / quiet control | 1 | 0.98 | 0.95 | 0.98 | 0.95 to 1 |  |
| noisy test / quiet control | 22.32 | 23.45 | 29.48 | 23.45 | 22.32 to 29.48 |  |

Delivery latency comes from database timestamps (loadtest/scenarios.sql), so only the database clock is used.
Phases run one after the other in the same stack, so they are compared within each run, not across runs.

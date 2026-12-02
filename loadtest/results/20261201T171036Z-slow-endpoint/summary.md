# Load scenario slow-endpoint: 3 runs

- Started: 2026-12-01T17:10:37Z
- Commit: 82c0359, working tree with uncommitted changes
- Machine: Mac16,12, Apple M4, 10 cores, 16 GB memory
- Docker engine: 4 CPUs, 7.7 GiB memory. Other containers running at the start: steadyflow-worker-2 steadyflow-api-1 steadyflow-worker-1 steadyflow-receiver-1 steadyflow-postgres-1 
- k6: k6 v2.4.0 (commit/devel, go1.27.4, darwin/arm64), on the host, reaching the API through the engine's port forwarding
- Stack: deploy/docker-compose.yml (PostgreSQL 18.7, 1 API and 2 worker containers, test receiver), application.yaml defaults, fresh database each run
- Load: 30s of warm-up (not reported), then control, test and after phases of 2m, 2m and 2m. 10 tenants share 200 events/s throughout. In the test phase one of the 20 endpoints hangs on every request, longer than the request timeout; from the after phase on it answers. 2 endpoints per tenant, both subscribed to every event, about 1 KB payloads
- Script: `loadtest/run.sh slow-endpoint 3`, k6 script `loadtest/scenarios.js`, delivery SQL `loadtest/scenarios.sql`

## Per run

| Run | k6 exit | Drained | Drain after k6 (s) | Most due tasks in the queue | Oldest due task, worst sample (s) |
|---|---|---|---|---|---|
| 1 | 0 | true | 122 | 218 | 0.5 |
| 2 | 99 | true | 121 | 43 | 0.1 |
| 3 | 0 | true | 123 | 40 | 0.1 |

Delivery, by phase and endpoint group. Latency is accepted -> first attempt, in ms. Tail: seconds from the group's last accepted event of the phase to its last first attempt.

| Run | Phase | Group | Events | Deliveries | Delivered | Dead-lettered | Unfinished | More than 1 attempt | p50 | p95 | p99 | Max | Tail (s) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control | healthy | 24001 | 45601 | 45601 | 0 | 0 | 0 | 46.9 | 98.9 | 109.5 | 165.8 | 0.1 |
| 1 | control | slow | 2401 | 2401 | 2401 | 0 | 0 | 2 | 46.2 | 97 | 108.4 | 160.6 | 0 |
| 1 | test | healthy | 24001 | 45601 | 45601 | 0 | 0 | 0 | 42.6 | 96.9 | 110.7 | 192.3 | 0.1 |
| 1 | test | slow | 2401 | 2401 | 2401 | 0 | 0 | 16 | 238811.1 | 321204.1 | 340980.1 | 357423.7 | 240.2 |
| 1 | after | healthy | 24000 | 45600 | 45600 | 0 | 0 | 0 | 42.9 | 99.7 | 118.1 | 328.9 | 0 |
| 1 | after | slow | 2400 | 2400 | 2400 | 0 | 0 | 0 | 119127.2 | 200705.5 | 220411.4 | 233883.8 | 120.2 |
| 2 | control | healthy | 23996 | 45592 | 45592 | 0 | 0 | 0 | 49.2 | 99.9 | 114.4 | 396.8 | 0 |
| 2 | control | slow | 2400 | 2400 | 2400 | 0 | 0 | 0 | 49.4 | 100.1 | 114.5 | 345.8 | 0 |
| 2 | test | healthy | 24001 | 45601 | 45601 | 0 | 0 | 0 | 49.1 | 98.1 | 110.3 | 345.9 | 0.1 |
| 2 | test | slow | 2401 | 2401 | 2401 | 0 | 0 | 20 | 240196.6 | 323689.6 | 343916.3 | 357478.4 | 240.4 |
| 2 | after | healthy | 24001 | 45601 | 45601 | 0 | 0 | 0 | 45.7 | 96 | 107.7 | 188.9 | 0 |
| 2 | after | slow | 2401 | 2401 | 2401 | 0 | 0 | 0 | 120532.4 | 202713.5 | 223335.7 | 238695.9 | 120.3 |
| 3 | control | healthy | 24000 | 45600 | 45600 | 0 | 0 | 0 | 42.2 | 95.6 | 111.1 | 266.7 | 0.1 |
| 3 | control | slow | 2400 | 2400 | 2400 | 0 | 0 | 0 | 41.6 | 95.1 | 111.1 | 227.9 | 0 |
| 3 | test | healthy | 24000 | 45600 | 45600 | 0 | 0 | 0 | 40.5 | 94 | 114.8 | 429.2 | 0 |
| 3 | test | slow | 2400 | 2400 | 2400 | 0 | 0 | 21 | 238478.8 | 322270.4 | 345691.4 | 356235.8 | 241.9 |
| 3 | after | healthy | 24000 | 45600 | 45600 | 0 | 0 | 0 | 47.1 | 98.9 | 115.4 | 203.5 | 0.1 |
| 3 | after | slow | 2400 | 2400 | 2400 | 0 | 0 | 0 | 121814.2 | 200941.3 | 222374.5 | 239199.5 | 121.8 |

Ingest, by k6 stream (`POST /v1/events` response time as seen from the host, in ms).

| Run | Stream | Rate/s | Tenants | Requests | Failed rate | Dropped | p50 | p95 | p99 | Max |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control_main | 200 | 10 | 24001 | 0 | 0 | 1.5 | 4.7 | 11.5 | 75.2 |
| 1 | test_main | 200 | 10 | 24001 | 0 | 0 | 1.5 | 5.1 | 15.2 | 103 |
| 1 | after_main | 200 | 10 | 24000 | 0 | 0 | 1.5 | 6.7 | 39.3 | 248.5 |
| 2 | control_main | 200 | 10 | 23996 | 0 | 4 | 1.5 | 5.3 | 14.1 | 543.9 |
| 2 | test_main | 200 | 10 | 24001 | 0 | 0 | 1.5 | 5 | 12.4 | 232.2 |
| 2 | after_main | 200 | 10 | 24001 | 0 | 0 | 1.5 | 4.8 | 9 | 93.3 |
| 3 | control_main | 200 | 10 | 24000 | 0 | 0 | 1.6 | 6.4 | 20.8 | 155 |
| 3 | test_main | 200 | 10 | 24000 | 0 | 0 | 1.6 | 6.3 | 27 | 216.5 |
| 3 | after_main | 200 | 10 | 24000 | 0 | 0 | 1.6 | 7 | 23.1 | 113.4 |

## Over the runs: median (lowest to highest)

| Phase | Group | First attempt p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Tail (s) | Unfinished, all runs |
|---|---|---|---|---|---|---|---|
| control | healthy | 46.9 (42.2 to 49.2) | 98.9 (95.6 to 99.9) | 111.1 (109.5 to 114.4) | 266.7 (165.8 to 396.8) | 0.1 (0 to 0.1) | 0 |
| control | slow | 46.2 (41.6 to 49.4) | 97 (95.1 to 100.1) | 111.1 (108.4 to 114.5) | 227.9 (160.6 to 345.8) | 0 (0 to 0) | 0 |
| test | healthy | 42.6 (40.5 to 49.1) | 96.9 (94 to 98.1) | 110.7 (110.3 to 114.8) | 345.9 (192.3 to 429.2) | 0.1 (0 to 0.1) | 0 |
| test | slow | 238811.1 (238478.8 to 240196.6) | 322270.4 (321204.1 to 323689.6) | 343916.3 (340980.1 to 345691.4) | 357423.7 (356235.8 to 357478.4) | 240.4 (240.2 to 241.9) | 0 |
| after | healthy | 45.7 (42.9 to 47.1) | 98.9 (96 to 99.7) | 115.4 (107.7 to 118.1) | 203.5 (188.9 to 328.9) | 0 (0 to 0.1) | 0 |
| after | slow | 120532.4 (119127.2 to 121814.2) | 200941.3 (200705.5 to 202713.5) | 222374.5 (220411.4 to 223335.7) | 238695.9 (233883.8 to 239199.5) | 120.3 (120.2 to 121.8) | 0 |

| Stream | Ingest p99 (ms) | Highest failed rate | Dropped, all runs |
|---|---|---|---|
| control_main | 14.1 (11.5 to 20.8) | 0 | 4 |
| test_main | 15.2 (12.4 to 27) | 0 | 0 |
| after_main | 23.1 (9 to 39.3) | 0 | 0 |

Ratios of accepted -> first attempt p95.

| Ratio | Run 1 | Run 2 | Run 3 | Median | Spread | Target |
|---|---|---|---|---|---|---|
| healthy test / healthy control | 0.98 | 0.98 | 0.98 | 0.98 | 0.98 to 0.98 | at most 1.2 |
| healthy after / healthy control | 1.01 | 0.96 | 1.03 | 1.01 | 0.96 to 1.03 |  |

Delivery latency comes from database timestamps (loadtest/scenarios.sql), so only the database clock is used.
Phases run one after the other in the same stack, so they are compared within each run, not across runs.

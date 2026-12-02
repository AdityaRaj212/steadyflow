# Load scenario slow-endpoint: 3 runs

- Started: 2026-12-01T13:32:07Z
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
| 1 | 99 | true | 13 | 295 | 0.3 |
| 2 | 99 | true | 13 | 433 | 1.1 |
| 3 | 99 | true | 10 | 273 | 0.2 |

Delivery, by phase and endpoint group. Latency is accepted -> first attempt, in ms. Tail: seconds from the group's last accepted event of the phase to its last first attempt.

| Run | Phase | Group | Events | Deliveries | Delivered | Dead-lettered | Unfinished | More than 1 attempt | p50 | p95 | p99 | Max | Tail (s) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control | healthy | 24000 | 45600 | 45600 | 0 | 0 | 0 | 52 | 101 | 109.9 | 184.3 | 0.1 |
| 1 | control | slow | 2400 | 2400 | 2400 | 0 | 0 | 0 | 50 | 99.9 | 110 | 150.5 | 0 |
| 1 | test | healthy | 23975 | 45552 | 45552 | 0 | 0 | 0 | 50.6 | 219.1 | 365 | 700.8 | 0.3 |
| 1 | test | slow | 2398 | 2398 | 2398 | 0 | 0 | 21 | 183614.6 | 236915.3 | 242972.2 | 251611.5 | 132.1 |
| 1 | after | healthy | 23960 | 45524 | 45524 | 0 | 0 | 0 | 42.5 | 110.7 | 293.1 | 515.2 | 0.1 |
| 1 | after | slow | 2396 | 2396 | 2396 | 0 | 0 | 0 | 64185.1 | 118381.8 | 123774.8 | 129328.3 | 12.1 |
| 2 | control | healthy | 23999 | 45598 | 45598 | 0 | 0 | 0 | 49.8 | 100.8 | 124 | 645.9 | 0 |
| 2 | control | slow | 2400 | 2400 | 2400 | 0 | 0 | 1 | 50.7 | 99.7 | 123 | 308.7 | 0.1 |
| 2 | test | healthy | 23996 | 45592 | 45592 | 0 | 0 | 0 | 45.8 | 133.7 | 249.4 | 409 | 0.4 |
| 2 | test | slow | 2400 | 2400 | 2400 | 0 | 0 | 19 | 183244.7 | 237113.7 | 242955.7 | 247606.1 | 132.1 |
| 2 | after | healthy | 23970 | 45543 | 45543 | 0 | 0 | 0 | 44.9 | 102.1 | 337.4 | 633.7 | 0 |
| 2 | after | slow | 2397 | 2397 | 2397 | 0 | 0 | 0 | 64226.4 | 117868.8 | 123608.9 | 128008.5 | 11.5 |
| 3 | control | healthy | 24001 | 45601 | 45601 | 0 | 0 | 0 | 48.4 | 99.6 | 109.6 | 185.1 | 0 |
| 3 | control | slow | 2401 | 2401 | 2401 | 0 | 0 | 1 | 49.2 | 98.8 | 110.1 | 133.7 | 0 |
| 3 | test | healthy | 23979 | 45560 | 45560 | 0 | 0 | 0 | 49.6 | 172.4 | 306.2 | 535.9 | 0.3 |
| 3 | test | slow | 2398 | 2398 | 2398 | 0 | 0 | 19 | 183402.8 | 237158.9 | 242847.2 | 247466.2 | 130.9 |
| 3 | after | healthy | 24001 | 45601 | 45601 | 0 | 0 | 0 | 40.6 | 95.1 | 252.1 | 323.9 | 0 |
| 3 | after | slow | 2401 | 2401 | 2401 | 0 | 0 | 0 | 64012.3 | 117712.1 | 123456.8 | 129279.5 | 10.6 |

Ingest, by k6 stream (`POST /v1/events` response time as seen from the host, in ms).

| Run | Stream | Rate/s | Tenants | Requests | Failed rate | Dropped | p50 | p95 | p99 | Max |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control_main | 200 | 10 | 24000 | 0 | 0 | 1.5 | 4.6 | 8.3 | 69.3 |
| 1 | test_main | 200 | 10 | 23975 | 0 | 26 | 1.6 | 7.9 | 100.5 | 475.6 |
| 1 | after_main | 200 | 10 | 23960 | 0 | 40 | 1.7 | 18 | 113.3 | 764.6 |
| 2 | control_main | 200 | 10 | 23999 | 0 | 2 | 1.5 | 6.7 | 35.9 | 440.5 |
| 2 | test_main | 200 | 10 | 23996 | 0 | 5 | 1.6 | 5.7 | 26 | 294.3 |
| 2 | after_main | 200 | 10 | 23970 | 0 | 30 | 1.6 | 6 | 46.4 | 625 |
| 3 | control_main | 200 | 10 | 24001 | 0 | 0 | 1.5 | 4.9 | 8.9 | 83.7 |
| 3 | test_main | 200 | 10 | 23979 | 0 | 22 | 1.6 | 7.5 | 63.9 | 486.1 |
| 3 | after_main | 200 | 10 | 24001 | 0 | 0 | 1.6 | 5.1 | 18.2 | 115.2 |

## Over the runs: median (lowest to highest)

| Phase | Group | First attempt p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Tail (s) | Unfinished, all runs |
|---|---|---|---|---|---|---|---|
| control | healthy | 49.8 (48.4 to 52) | 100.8 (99.6 to 101) | 109.9 (109.6 to 124) | 185.1 (184.3 to 645.9) | 0 (0 to 0.1) | 0 |
| control | slow | 50 (49.2 to 50.7) | 99.7 (98.8 to 99.9) | 110.1 (110 to 123) | 150.5 (133.7 to 308.7) | 0 (0 to 0.1) | 0 |
| test | healthy | 49.6 (45.8 to 50.6) | 172.4 (133.7 to 219.1) | 306.2 (249.4 to 365) | 535.9 (409 to 700.8) | 0.3 (0.3 to 0.4) | 0 |
| test | slow | 183402.8 (183244.7 to 183614.6) | 237113.7 (236915.3 to 237158.9) | 242955.7 (242847.2 to 242972.2) | 247606.1 (247466.2 to 251611.5) | 132.1 (130.9 to 132.1) | 0 |
| after | healthy | 42.5 (40.6 to 44.9) | 102.1 (95.1 to 110.7) | 293.1 (252.1 to 337.4) | 515.2 (323.9 to 633.7) | 0 (0 to 0.1) | 0 |
| after | slow | 64185.1 (64012.3 to 64226.4) | 117868.8 (117712.1 to 118381.8) | 123608.9 (123456.8 to 123774.8) | 129279.5 (128008.5 to 129328.3) | 11.5 (10.6 to 12.1) | 0 |

| Stream | Ingest p99 (ms) | Highest failed rate | Dropped, all runs |
|---|---|---|---|
| control_main | 8.9 (8.3 to 35.9) | 0 | 2 |
| test_main | 63.9 (26 to 100.5) | 0 | 53 |
| after_main | 46.4 (18.2 to 113.3) | 0 | 70 |

Ratios of accepted -> first attempt p95.

| Ratio | Run 1 | Run 2 | Run 3 | Median | Spread | Target |
|---|---|---|---|---|---|---|
| healthy test / healthy control | 2.17 | 1.33 | 1.73 | 1.73 | 1.33 to 2.17 | at most 1.2 |
| healthy after / healthy control | 1.1 | 1.01 | 0.95 | 1.01 | 0.95 to 1.1 |  |

Delivery latency comes from database timestamps (loadtest/scenarios.sql), so only the database clock is used.
Phases run one after the other in the same stack, so they are compared within each run, not across runs.

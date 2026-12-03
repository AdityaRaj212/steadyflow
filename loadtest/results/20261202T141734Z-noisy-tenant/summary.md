# Load scenario noisy-tenant: 3 runs

- Started: 2026-12-02T14:17:35Z
- Commit: 22c28a0, working tree with uncommitted changes
- Machine: Mac16,12, Apple M4, 10 cores, 16 GB memory
- Docker engine: 4 CPUs, 7.7 GiB memory. Other containers running at the start: steadyflow-worker-2 steadyflow-api-1 steadyflow-worker-1 steadyflow-receiver-1 steadyflow-postgres-1 
- k6: k6 v2.4.0 (commit/devel, go1.27.4, darwin/arm64), on the host, reaching the API through the engine's port forwarding
- Stack: deploy/docker-compose.yml (PostgreSQL 18.7, 1 API and 2 worker containers, test receiver), application.yaml defaults, fresh database each run
- Load: 30s of warm-up (not reported), then control, test and after phases of 2m, 30s and 2m. 10 quiet tenants share 200 events/s throughout. In the test phase one noisy tenant also sends 25 times one quiet tenant's rate, with its ingest limit raised for it. 2 endpoints per tenant, both subscribed to every event, about 1 KB payloads
- Script: `loadtest/run.sh noisy-tenant 3`, k6 script `loadtest/scenarios.js`, delivery SQL `loadtest/scenarios.sql`

## Per run

| Run | k6 exit | Drained | Drain after k6 (s) | Most due tasks in the queue | Oldest due task, worst sample (s) |
|---|---|---|---|---|---|
| 1 | 99 | true | 0 | 11045 | 10.5 |
| 2 | 99 | true | 0 | 6053 | 5.3 |
| 3 | 99 | true | 0 | 9900 | 8.3 |

Delivery, by phase and endpoint group. Latency is accepted -> first attempt, in ms. Tail: seconds from the group's last accepted event of the phase to its last first attempt.

| Run | Phase | Group | Events | Deliveries | Delivered | Dead-lettered | Unfinished | More than 1 attempt | p50 | p95 | p99 | Max | Tail (s) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control | quiet | 23977 | 47954 | 47954 | 0 | 0 | 0 | 42.9 | 97.8 | 133.9 | 409.4 | 0.1 |
| 1 | test | noisy | 14479 | 28958 | 28958 | 0 | 0 | 0 | 6953.1 | 11383.7 | 20677.1 | 34562.2 | 15.1 |
| 1 | test | quiet | 5821 | 11642 | 11642 | 0 | 0 | 0 | 3977.9 | 8155.7 | 8540.6 | 9686.9 | 9.7 |
| 1 | after | quiet | 23190 | 46380 | 46380 | 0 | 0 | 0 | 57.7 | 7713.4 | 9820.6 | 10299.6 | 0.1 |
| 2 | control | quiet | 23941 | 47882 | 47882 | 0 | 0 | 0 | 41.4 | 98.8 | 226.7 | 730.3 | 0.1 |
| 2 | test | noisy | 13713 | 27426 | 27426 | 0 | 0 | 0 | 3975.1 | 13002.8 | 19270.6 | 29133.7 | 1.1 |
| 2 | test | quiet | 5526 | 11052 | 11052 | 0 | 0 | 0 | 3251.9 | 9480.8 | 10242.6 | 10332.2 | 0.6 |
| 2 | after | quiet | 17761 | 35522 | 35522 | 0 | 0 | 0 | 40.9 | 98.7 | 124.7 | 230.5 | 0.1 |
| 3 | control | quiet | 24001 | 48002 | 48002 | 0 | 0 | 0 | 47.6 | 103.8 | 179.9 | 467.3 | 0.1 |
| 3 | test | noisy | 14790 | 29580 | 29580 | 0 | 0 | 0 | 5011.8 | 8389.5 | 15738 | 23715.1 | 12.2 |
| 3 | test | quiet | 5950 | 11900 | 11900 | 0 | 0 | 0 | 4531.8 | 8306.5 | 8428.7 | 8559.2 | 8.6 |
| 3 | after | quiet | 23835 | 47670 | 47670 | 0 | 0 | 0 | 50.4 | 4819.9 | 7816.9 | 8566 | 0 |

Ingest, by k6 stream (`POST /v1/events` response time as seen from the host, in ms).

| Run | Stream | Rate/s | Tenants | Requests | Failed rate | Dropped | p50 | p95 | p99 | Max |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control_main | 200 | 10 | 23977 | 0 | 24 | 1.6 | 8.4 | 41.3 | 464.7 |
| 1 | test_main | 200 | 10 | 5821 | 0 | 180 | 261.2 | 1252 | 1488.4 | 2181.1 |
| 1 | after_main | 200 | 10 | 23221 | 0.0013349984927436371 | 780 | 3.4 | 106 | 4629.4 | 10616.7 |
| 1 | test_noisy | 500 | 1 | 14479 | 0 | 522 | 268.4 | 1235 | 1510.7 | 2190.5 |
| 2 | control_main | 200 | 10 | 23941 | 0 | 59 | 1.6 | 11 | 135.3 | 905.1 |
| 2 | test_main | 200 | 10 | 5515 | 0.0021758839528558476 | 463 | 37.7 | 2037.6 | 2483.6 | 33191.2 |
| 2 | after_main | 200 | 10 | 23925 | 0.25763845350052245 | 76 | 1.7 | 7.4 | 46.7 | 31742.3 |
| 2 | test_noisy | 500 | 1 | 13670 | 0.0016825164594001464 | 1264 | 38.2 | 2039.4 | 2506.8 | 32194.2 |
| 3 | control_main | 200 | 10 | 24001 | 0 | 0 | 1.5 | 9.2 | 79.4 | 426.5 |
| 3 | test_main | 200 | 10 | 5950 | 0 | 51 | 26.6 | 386.9 | 642.7 | 1056.7 |
| 3 | after_main | 200 | 10 | 23835 | 0 | 165 | 2 | 116.6 | 741.7 | 2126.1 |
| 3 | test_noisy | 500 | 1 | 14790 | 0 | 211 | 27.5 | 394.9 | 686.6 | 1219.9 |

## Over the runs: median (lowest to highest)

| Phase | Group | First attempt p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Tail (s) | Unfinished, all runs |
|---|---|---|---|---|---|---|---|
| control | quiet | 42.9 (41.4 to 47.6) | 98.8 (97.8 to 103.8) | 179.9 (133.9 to 226.7) | 467.3 (409.4 to 730.3) | 0.1 (0.1 to 0.1) | 0 |
| test | noisy | 5011.8 (3975.1 to 6953.1) | 11383.7 (8389.5 to 13002.8) | 19270.6 (15738 to 20677.1) | 29133.7 (23715.1 to 34562.2) | 12.2 (1.1 to 15.1) | 0 |
| test | quiet | 3977.9 (3251.9 to 4531.8) | 8306.5 (8155.7 to 9480.8) | 8540.6 (8428.7 to 10242.6) | 9686.9 (8559.2 to 10332.2) | 8.6 (0.6 to 9.7) | 0 |
| after | quiet | 50.4 (40.9 to 57.7) | 4819.9 (98.7 to 7713.4) | 7816.9 (124.7 to 9820.6) | 8566 (230.5 to 10299.6) | 0.1 (0 to 0.1) | 0 |

| Stream | Ingest p99 (ms) | Highest failed rate | Dropped, all runs |
|---|---|---|---|
| control_main | 79.4 (41.3 to 135.3) | 0 | 83 |
| test_main | 1488.4 (642.7 to 2483.6) | 0.0021758839528558476 | 694 |
| test_noisy | 1510.7 (686.6 to 2506.8) | 0.0016825164594001464 | 1997 |
| after_main | 741.7 (46.7 to 4629.4) | 0.25763845350052245 | 1021 |

Ratios of accepted -> first attempt p95.

| Ratio | Run 1 | Run 2 | Run 3 | Median | Spread | Target |
|---|---|---|---|---|---|---|
| quiet test / quiet control | 83.39 | 95.96 | 80.02 | 83.39 | 80.02 to 95.96 | at most 2, once F-14 is built (not yet) |
| quiet after / quiet control | 78.87 | 1 | 46.43 | 46.43 | 1 to 78.87 |  |
| noisy test / quiet control | 116.4 | 131.61 | 80.82 | 116.4 | 80.82 to 131.61 |  |

Delivery latency comes from database timestamps (loadtest/scenarios.sql), so only the database clock is used.
Phases run one after the other in the same stack, so they are compared within each run, not across runs.

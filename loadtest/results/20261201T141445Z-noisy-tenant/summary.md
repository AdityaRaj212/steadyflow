# Load scenario noisy-tenant: 3 runs

- Started: 2026-12-01T14:14:45Z
- Commit: 82c0359, working tree with uncommitted changes
- Machine: Mac16,12, Apple M4, 10 cores, 16 GB memory
- Docker engine: 4 CPUs, 7.7 GiB memory. Other containers running at the start: steadyflow-worker-2 steadyflow-api-1 steadyflow-worker-1 steadyflow-receiver-1 steadyflow-postgres-1 
- k6: k6 v2.4.0 (commit/devel, go1.27.4, darwin/arm64), on the host, reaching the API through the engine's port forwarding
- Stack: deploy/docker-compose.yml (PostgreSQL 18.7, 1 API and 2 worker containers, test receiver), application.yaml defaults, fresh database each run
- Load: 30s of warm-up (not reported), then control, test and after phases of 2m, 2m and 2m. 10 quiet tenants share 200 events/s throughout. In the test phase one noisy tenant also sends 25 times one quiet tenant's rate, with its ingest limit raised for it. 2 endpoints per tenant, both subscribed to every event, about 1 KB payloads
- Script: `loadtest/run.sh noisy-tenant 3`, k6 script `loadtest/scenarios.js`, delivery SQL `loadtest/scenarios.sql`

## Per run

| Run | k6 exit | Drained | Drain after k6 (s) | Most due tasks in the queue | Oldest due task, worst sample (s) |
|---|---|---|---|---|---|
| 1 | 99 | true | 1 | 15191 | 12.5 |
| 2 | 99 | true | 0 | 6135 | 24.1 |
| 3 | 99 | true | 0 | 14637 | 12.4 |

Delivery, by phase and endpoint group. Latency is accepted -> first attempt, in ms. Tail: seconds from the group's last accepted event of the phase to its last first attempt.

| Run | Phase | Group | Events | Deliveries | Delivered | Dead-lettered | Unfinished | More than 1 attempt | p50 | p95 | p99 | Max | Tail (s) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control | quiet | 24000 | 48000 | 48000 | 0 | 0 | 0 | 48.1 | 97.4 | 108.7 | 214.4 | 0.1 |
| 1 | test | noisy | 41639 | 83278 | 83278 | 0 | 0 | 0 | 17557.8 | 49400.6 | 64323 | 107619.6 | 35.6 |
| 1 | test | quiet | 16833 | 33666 | 33666 | 0 | 0 | 0 | 17147.8 | 49163.1 | 49719.1 | 50079.7 | 35.2 |
| 1 | after | quiet | 11584 | 23168 | 23168 | 0 | 0 | 0 | 44.6 | 110.8 | 347.1 | 750.8 | 0.1 |
| 2 | control | quiet | 20788 | 41576 | 41576 | 0 | 0 | 0 | 2070.7 | 22365.4 | 24313.4 | 24910.8 | 0 |
| 2 | test | noisy | 34993 | 69986 | 69986 | 0 | 0 | 0 | 11950.2 | 18532.4 | 26745 | 57929.6 | 15.5 |
| 2 | test | quiet | 13889 | 27778 | 27778 | 0 | 0 | 0 | 11933.3 | 18163.3 | 18736.9 | 18977.2 | 13.3 |
| 2 | after | quiet | 11983 | 23966 | 23966 | 0 | 0 | 0 | 52.7 | 111 | 451.8 | 629.7 | 0.1 |
| 3 | control | quiet | 24000 | 48000 | 48000 | 0 | 0 | 0 | 45.8 | 98 | 109.5 | 219.2 | 0.1 |
| 3 | test | noisy | 49607 | 99214 | 99214 | 0 | 0 | 0 | 11090 | 26071.6 | 37595.5 | 73722.9 | 21.2 |
| 3 | test | quiet | 20111 | 40222 | 40222 | 0 | 0 | 0 | 10209.7 | 25976.2 | 26442.1 | 26680.1 | 17.9 |
| 3 | after | quiet | 11848 | 23696 | 23696 | 0 | 0 | 0 | 36.6 | 98.5 | 377.6 | 521.9 | 0 |

Ingest, by k6 stream (`POST /v1/events` response time as seen from the host, in ms).

| Run | Stream | Rate/s | Tenants | Requests | Failed rate | Dropped | p50 | p95 | p99 | Max |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | control_main | 200 | 10 | 24000 | 0 | 0 | 1.5 | 5.1 | 12.4 | 93.7 |
| 1 | test_main | 200 | 10 | 16854 | 0.001245995016019936 | 7141 | 267.6 | 4797.8 | 7083.2 | 41222.8 |
| 1 | after_main | 200 | 10 | 23857 | 0.5172905226977407 | 143 | 0.1 | 8.5 | 85.2 | 60003.9 |
| 1 | test_noisy | 500 | 1 | 41717 | 0.001869741352446245 | 18281 | 263.2 | 4818.7 | 7202.2 | 44037.2 |
| 2 | control_main | 200 | 10 | 20794 | 0.00028854477253053765 | 3207 | 40.9 | 3317.3 | 5308.6 | 10432.5 |
| 2 | test_main | 200 | 10 | 19202 | 0.2766899281324862 | 4795 | 1810.4 | 2894.7 | 3472.9 | 58719 |
| 2 | after_main | 200 | 10 | 23919 | 0.5019022534386889 | 82 | 1.3 | 6.1 | 31.8 | 60000.3 |
| 2 | test_noisy | 500 | 1 | 47766 | 0.26740777959217854 | 12227 | 1831 | 2896.2 | 3487.2 | 59116.4 |
| 3 | control_main | 200 | 10 | 24000 | 0 | 0 | 1.5 | 4.8 | 10.1 | 92.2 |
| 3 | test_main | 200 | 10 | 20124 | 0.0006459948320413437 | 3875 | 30.3 | 2695.6 | 3211.3 | 41998.8 |
| 3 | after_main | 200 | 10 | 23909 | 0.5073403320925175 | 91 | 0.1 | 5 | 37.5 | 60003.1 |
| 3 | test_noisy | 500 | 1 | 49681 | 0.001489503029327107 | 10309 | 29.5 | 2689.9 | 3257.7 | 42002.2 |

## Over the runs: median (lowest to highest)

| Phase | Group | First attempt p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Tail (s) | Unfinished, all runs |
|---|---|---|---|---|---|---|---|
| control | quiet | 48.1 (45.8 to 2070.7) | 98 (97.4 to 22365.4) | 109.5 (108.7 to 24313.4) | 219.2 (214.4 to 24910.8) | 0.1 (0 to 0.1) | 0 |
| test | noisy | 11950.2 (11090 to 17557.8) | 26071.6 (18532.4 to 49400.6) | 37595.5 (26745 to 64323) | 73722.9 (57929.6 to 107619.6) | 21.2 (15.5 to 35.6) | 0 |
| test | quiet | 11933.3 (10209.7 to 17147.8) | 25976.2 (18163.3 to 49163.1) | 26442.1 (18736.9 to 49719.1) | 26680.1 (18977.2 to 50079.7) | 17.9 (13.3 to 35.2) | 0 |
| after | quiet | 44.6 (36.6 to 52.7) | 110.8 (98.5 to 111) | 377.6 (347.1 to 451.8) | 629.7 (521.9 to 750.8) | 0.1 (0 to 0.1) | 0 |

| Stream | Ingest p99 (ms) | Highest failed rate | Dropped, all runs |
|---|---|---|---|
| control_main | 12.4 (10.1 to 5308.6) | 0.00028854477253053765 | 3207 |
| test_main | 3472.9 (3211.3 to 7083.2) | 0.2766899281324862 | 15811 |
| test_noisy | 3487.2 (3257.7 to 7202.2) | 0.26740777959217854 | 40817 |
| after_main | 37.5 (31.8 to 85.2) | 0.5172905226977407 | 316 |

Ratios of accepted -> first attempt p95.

| Ratio | Run 1 | Run 2 | Run 3 | Median | Spread | Target |
|---|---|---|---|---|---|---|
| quiet test / quiet control | 504.75 | 0.81 | 265.06 | 265.06 | 0.81 to 504.75 | at most 2, once F-14 is built (not yet) |
| quiet after / quiet control | 1.14 | 0 | 1.01 | 1.01 | 0 to 1.14 |  |
| noisy test / quiet control | 507.19 | 0.83 | 266.04 | 266.04 | 0.83 to 507.19 |  |

Delivery latency comes from database timestamps (loadtest/scenarios.sql), so only the database clock is used.
Phases run one after the other in the same stack, so they are compared within each run, not across runs.

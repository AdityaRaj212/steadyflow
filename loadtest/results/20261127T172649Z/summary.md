# Load baseline: 3 runs

- Started: 2026-11-27T17:26:49Z
- Commit: 3e54a9d, working tree with uncommitted changes
- Machine: Mac16,12, Apple M4, 10 cores, 16 GB memory
- Docker engine: 4 CPUs, 7.7 GiB memory. Other containers running at the start: steadyflow-receiver-1 
- k6: k6 v2.4.0 (commit/devel, go1.27.4, darwin/arm64), on the host, reaching the API through the engine's port forwarding
- Stack: deploy/docker-compose.yml (PostgreSQL 18.7, 1 API and 2 worker containers, test receiver), application.yaml defaults, fresh database each run
- Load: 200 events/s for 10m after 30s of warm-up at the same rate, 10 tenants round robin, 2 endpoints per event, about 1 KB payloads
- Script: `loadtest/run.sh 3`

## Per run

| Run | Requests | Failed rate | Dropped iterations | Events | Deliveries | Delivered | Dead-lettered | Unfinished | More than 1 attempt | k6 exit |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | 120001 | 0 | 0 | 120001 | 240002 | 240002 | 0 | 0 | 0 | 0 |
| 2 | 117908 | 0.0015775011025545341 | 2093 | 117722 | 235444 | 235444 | 0 | 0 | 0 | 99 |
| 3 | 119997 | 0 | 4 | 119997 | 239994 | 239994 | 0 | 0 | 0 | 99 |

| Metric | Run 1 | Run 2 | Run 3 | Median | Spread | Target |
|---|---|---|---|---|---|---|
| Events accepted/s | 200 | 196.2 | 200 | 200 | 196.2 to 200 |  |
| Ingest p50 (ms) | 1.5 | 1.5 | 1.5 | 1.5 | 1.5 to 1.5 |  |
| Ingest p95 (ms) | 4.8 | 5.6 | 4.7 | 4.8 | 4.7 to 5.6 |  |
| Ingest p99 (ms) | 14 | 725.9 | 12.1 | 14 | 12.1 to 725.9 | < 100 |
| Accepted to first attempt p50 (ms) | 46.6 | 49.4 | 51.2 | 49.4 | 46.6 to 51.2 |  |
| Accepted to first attempt p95 (ms) | 98.5 | 103 | 99.6 | 99.6 | 98.5 to 103 | < 1000 |
| Accepted to first attempt p99 (ms) | 109.6 | 349 | 109.8 | 109.8 | 109.6 to 349 |  |
| Accepted to delivered p95 (ms) | 105.1 | 107.6 | 105.9 | 105.9 | 105.1 to 107.6 |  |
| First attempts/s | 400 | 392.4 | 400 | 400 | 392.4 to 400 |  |
| Most due tasks in the queue | 38 | 40 | 40 | 40 | 38 to 40 |  |
| Oldest due task, worst sample (s) | 0.1 | 6 | 0.1 | 0.1 | 0.1 to 6 |  |
| Drain after k6 (s) | 0 | 0 | 0 | 0 | 0 to 0 |  |

Ingest latency is k6's http_req_duration for POST /v1/events in the measured phase, as seen from the host.
Delivery latency comes from database timestamps (loadtest/results.sql), so only the database clock is used.
Spread is the lowest and highest value over the runs.

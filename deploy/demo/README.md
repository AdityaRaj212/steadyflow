# M3 demo: watching the engine's reliability work

Scripts that make each M3 behaviour happen on the local Compose stack, so you can watch it in the database.
They are a walkthrough, not the proof. The proof is the integration tests (`ReliabilityIT`,
`WorkerReliabilityIT`, `RequeueIT`, `DatabaseOutageIT`), each against its own PostgreSQL container.

| File | What it is |
|---|---|
| `m3.sh` | Runs each scenario, explains what to look for, then checks the outcome (PASS or FAIL) |
| `watch.sh` | Redraws a live view of the queue, the attempt history and the delivery log every second |
| `watch.sql` | The queries behind `watch.sh`, for psql or a GUI client |
| `m3.override.yml` | Short demo timings for the workers (lease 9s, step timeout 15s, 3 attempts, grace 5s) |

## Running it

You need the stack up (`docker compose up -d` from `deploy/`), `curl`, `jq`, and your operator key.

```sh
# Terminal 1: the live database view
deploy/demo/watch.sh

# Terminal 2: the walkthrough, which pauses before each scenario
export OPERATOR_KEY=...        # the key whose SHA-256 is OPERATOR_KEY_HASH in deploy/.env
deploy/demo/m3.sh              # every scenario, then puts the workers back on normal timings
deploy/demo/m3.sh crash zombie # or only some of them
deploy/demo/m3.sh restore      # put the workers back on application.yaml's timings
```

`PAUSE=0` runs it without waiting for Enter. Each run creates tenants named `m3demo-<time>`, and
`watch.sh` shows those by default; `deploy/demo/watch.sh '%'` shows every tenant's deliveries.

The scenarios stop and start containers: `docker kill`, `docker pause`, `docker stop`, and stopping
PostgreSQL. If the script fails or you press Ctrl-C, it unpauses and restarts whatever it touched. Nothing
is deleted.

## Reading the live view

- **engine.task** is the queue. The row exists only while the step is waiting or leased. `run_at` means
  "due at" when nobody owns the task, and "lease expires at" when somebody does, so the `state` column
  says which. `token` is the fencing token: every write that ends a worker's ownership deletes the row
  or moves the token. `budget_from` is `requeued_at_attempt` (ADR 0022).
- **status** puts the tenant-facing `webhook.delivery.status` next to the engine's run and step.
- **engine.step_attempt** has one row per claim that ran the handler. An outcome of `-` means it is
  running, or its worker never reported back. `waited_before` is the real gap since the previous attempt
  finished: the backoff plus up to 2s of idle polling.
- **webhook.delivery_attempt** is what the tenant sees. A row with no duration means the outcome is
  unknown: the request may have reached the receiver.

To use a GUI instead (TablePlus, DBeaver, pgAdmin), connect to `127.0.0.1:5432`, database and user
`steadyflow`, with the password from `deploy/.env`. Then run the queries in `watch.sql`, replacing
`:'tenant'` and `:limit`.

## Doing it by hand

Every scenario follows the same pattern. Create an endpoint at the test receiver, set the receiver's
mode, post an event, then interfere with a container while the step runs. The receiver's control API is
on `127.0.0.1:9000`:

```sh
curl -X PUT 127.0.0.1:9000/_control/endpoints/<name>/secret --data-binary 'whsec_...'  # from the endpoint create response
curl -X PUT 127.0.0.1:9000/_control/endpoints/<name>/mode   --data-binary fail         # ok | fail | hang (answers after 2 min)
```

Register the endpoint with the URL `http://receiver:9000/hooks/<name>`, the address workers use inside
the Compose network. Use a name with no `/`, because the receiver's control API can't route one.

Subscribe each endpoint to its own event type, such as `demo.crash`, and post the event with that
`Event-Type`. An endpoint subscribed to `*` also receives every other event the tenant posts, so one
event would fan out to all your test endpoints at once. Apply
the demo timings first, or the waits are long. Under the defaults, the lease is 30s and a step gets 8
attempts.

```sh
cd deploy && docker compose -f docker-compose.yml -f demo/m3.override.yml up -d --wait
```

To find which container runs a step, take the `worker` column in `step_attempt`. The worker id is
`<container id>-<random>`, so `docker inspect -f '{{.Name}}' <part before the last dash>` names the
container.

| Scenario | Receiver mode | What you do while the step runs | What the database should show |
|---|---|---|---|
| retry (S-4) | `fail` | nothing | attempts 1 to 3 `RETRY`, gaps within 1s then 2s plus polling; run and delivery `DEAD_LETTERED`; task row gone |
| requeue (F-5) | switch to `ok`, then `POST /v1/deliveries/{id}/requeue` | try it twice, and with another tenant's key | 202, then attempt 4 `COMPLETED`; second requeue 409; other tenant 404 |
| heartbeat | `hang` | watch for 15s | the same owner the whole time, lease jumping back every 3s; then attempt 1 `RETRY step timed out after PT15S`, and its delivery log row finished with `step execution timeout` (ADR 0023) |
| crash (S-1) | `hang`, then `ok` | `docker kill <container>` | lease counts down without renewal, then another worker runs attempt 2; attempt 1 stays `-` |
| zombie (S-2) | `hang`, then `ok` | `docker pause <container>`, wait for attempt 2, then `docker unpause` | attempt 2 `COMPLETED`, attempt 1 stays `-`; the zombie's log says `lease lost ... result discarded` |
| shutdown (S-6) | `hang`, then `ok` | `docker stop <container>` | after about 5s the task is `due now` at attempt 0; the other worker runs attempt 1; a single step_attempt row |
| exhausted (S-11) | `hang` | `docker kill` the owner on each of 3 attempts | attempts 1 to 3 all `-`, no attempt 4; `attempts exhausted: ...`; delivery `DEAD_LETTERED` |
| outage (S-7) | `ok` | `docker compose stop postgres`, call the API, then `start postgres` | API returns 503 `service_unavailable`; workers stay up and log `claim failed, backing off` |

## What these scripts can't show

These behaviours have no external trigger. Each is covered by a test:

- **Defer.** No step uses it until the M4 circuit breaker (`ReliabilityIT`).
- **T3 retry during an outage.** A worker that finishes a step while PostgreSQL is down retries recording
  the result every lease/10 until its lease would expire (`ReliabilityIT`).
- **A zombie's write rejected by the fence.** In the zombie scenario, the heartbeat usually notices the
  lost lease first. `WorkerReliabilityIT` holds a step back until after takeover, to show the write
  itself being rejected.
- **Backoff bounds over many draws** (`BackoffTest`). **Virtual-thread pinning under load** (`PinningIT`).

```sh
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock   # Docker Desktop on macOS
./mvnw -pl engine-worker -am verify   # engine-core and engine-worker tests, including the ITs above
./mvnw verify                         # everything
```

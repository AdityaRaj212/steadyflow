# System design

Status: approved (Phase 1, 2026-11-12). The owner approved decisions D1 to D15 as written here. In Phase 2 each becomes an ADR in [docs/adr/](adr/), and from then on the ADRs are the record: a later change is made by a new ADR, not by editing this section.

This document describes how steadyflow meets [requirements.md](requirements.md). IDs such as F-3 (functional requirement), S-1 (failure scenario) and Q-9 (open question) refer to that document. Decisions are numbered D1 to D15 and summarised in [section 13](#13-decisions-summary). SQL in this document is illustrative and shows the idea; the final statements are written and tested in Phase 3.

## 1. Context

```mermaid
flowchart LR
    client["Tenant's system<br/>(sends events, manages endpoints)"]
    receiver["Tenant's receiver<br/>(HTTP endpoint that gets webhooks)"]
    subgraph steadyflow
        api["API role<br/>(webhook-service)"]
        worker["Worker role<br/>(webhook-service + engine)"]
        pg[("PostgreSQL<br/>single source of truth")]
    end
    client -- "HTTPS + API key" --> api
    api -- "short transactions" --> pg
    worker -- "claim / complete" --> pg
    worker -- "signed POST" --> receiver
```

A tenant's system calls the steadyflow API to register endpoints and to send events. The API writes everything to PostgreSQL and returns. Workers, which are separate processes, pull work from PostgreSQL, deliver each event to each subscribed endpoint with a signature, and record the outcome. Nothing important lives only in memory: if every steadyflow process is killed, the database still says exactly what has been done and what remains.

## 2. The core idea in plain words

Four ideas carry most of the design. The rest of the document is detail on top of them.

1. **Everything waiting to happen is a row in one `task` table.** A step that should run now, a retry that should run in 30 seconds, a delayed step that should run tomorrow, and a compensation (an undo action, D5): each is a task row with a `run_at` time. Workers repeatedly ask "give me tasks whose `run_at` has passed". One mechanism covers steps, retries, timers and compensations.
2. **A claimed task becomes invisible until its lease runs out.** Claiming a task moves its `run_at` forward by the lease duration, for example 30 seconds. If the worker finishes, it deletes the task. If the worker dies, nothing happens, and once the 30 seconds pass the task becomes due again and another worker takes it. Crash recovery needs no extra machinery. (Amazon SQS calls this a visibility timeout.)
3. **Every claim gets a new fencing token, and every write checks it.** A fencing token is a counter that goes up each time a task is claimed. A worker can save results only if the task still carries the token it was given. A worker that froze, lost its lease and then woke up holds an old token, so its writes match zero rows and are discarded (S-2).
4. **Never hold a transaction open across a network call.** A step runs as: short transaction to claim, then the HTTP call with no transaction open, then a short transaction to record the result. The database is never waiting on a slow receiver, and a small connection pool can serve many deliveries in flight.

All times used for leases and timers come from the database clock (`now()`), never from a worker's clock. Workers can disagree about the time without breaking correctness.

## 3. Components and deployment

### D1. Deployment topology (answers Q-9)

**Problem.** The engine must not depend on webhook code (CLAUDE.md), yet the worker that runs webhook deliveries needs the webhook code. How many deployable programs do we build?

**Options.**

1. **One application with two roles (recommended).** `webhook-service` builds a single runnable jar that contains the engine libraries. A setting such as `steadyflow.roles=api` or `steadyflow.roles=worker` decides what a process does. Docker Compose runs one API container and two or more worker containers from the same image.
2. **Two applications**: a webhook API app and a webhook worker app. This needs an extra Maven module beyond the fixed list, and the two would share almost all their code.
3. **Engine as a separate server** that calls webhook code remotely (the Temporal model). This adds a network protocol between engine and handlers, which is far more than this project needs.

**Recommendation: option 1.** The dependency arrow points one way only (webhook → engine). The module list stays as fixed. Separate containers per role still let the chaos suite kill workers without touching the API.

### Modules

```mermaid
flowchart TB
    core["engine-core<br/>library: definitions, schema,<br/>repositories, retry, fencing"]
    workerlib["engine-worker<br/>library: poll loop, executor,<br/>heartbeats, shutdown"]
    webhook["webhook-service<br/>runnable app: REST API,<br/>delivery step, signing, breaker"]
    chaos["chaos<br/>JUnit + Testcontainers fault tests,<br/>test receiver"]
    load["loadtest<br/>k6 scripts + run script"]
    deploy["deploy<br/>Dockerfile, docker-compose.yml"]
    workerlib --> core
    webhook --> core
    webhook --> workerlib
    chaos -. "runs container image of" .-> webhook
    load -. "drives HTTP API of" .-> webhook
```

| Module | Kind | Responsibility |
|---|---|---|
| `engine-core` | Library | Workflow definition API, engine tables and migrations, repositories, claim and fencing SQL, retry policy, saga logic, dead-letter operations. No web code and no webhook knowledge. |
| `engine-worker` | Library | Worker runtime: poll loop, bounded executor, heartbeats, graceful shutdown, engine metrics. |
| `webhook-service` | Spring Boot app | Tenants, endpoints, events, deliveries, REST API, the delivery step handler, signing, circuit breaker, outbound URL policy. Runs as API role, worker role, or both. |
| `chaos` | Test module | Fault-injection tests and the invariant checker. Also holds the test receiver (section 6.6). |
| `loadtest` | Scripts | k6 scenarios plus a script that records machine info, configuration and git commit with each result. |
| `deploy` | Files | Dockerfile, Docker Compose file, PostgreSQL settings. |

### Runtime on the laptop

```mermaid
flowchart LR
    k6["k6 (on the Mac host)"]
    subgraph vm ["colima VM / Docker Compose"]
        api["api x1"]
        w1["worker x2+"]
        pg[("postgres")]
        rx["test-receiver<br/>(test and load runs only)"]
    end
    k6 --> api
    api --> pg
    w1 --> pg
    w1 --> rx
```

k6 runs on the host, outside the Docker VM, so it doesn't compete for the VM's fixed CPU budget (Q-11).

## 4. Data model

Each module owns its tables. The engine's tables know nothing about tenants or webhooks: they carry an opaque `partition_key` (the webhook service puts the tenant ID there) that the engine can use for fairness (F-14) without knowing what it means. Schema changes happen only through versioned migrations (D12).

```mermaid
erDiagram
    WORKFLOW_RUN ||--o{ STEP_RUN : has
    WORKFLOW_RUN ||--o| TASK : "has at most one pending"
    STEP_RUN ||--o{ STEP_ATTEMPT : has
    TENANT ||--o{ API_KEY : "authenticates with"
    TENANT ||--o{ RATE_LIMIT_BUCKET : "is limited by"
    TENANT ||--o{ TENANT_RATE_LIMIT : "may override"
    TENANT ||--o{ ENDPOINT : owns
    ENDPOINT ||--o{ ENDPOINT_SECRET : "signs with"
    ENDPOINT ||--o| ENDPOINT_CIRCUIT : "has state"
    TENANT ||--o{ EVENT : sends
    EVENT ||--o{ DELIVERY : "fans out to"
    ENDPOINT ||--o{ DELIVERY : receives
    DELIVERY ||--o{ DELIVERY_ATTEMPT : logs
    DELIVERY }o--|| WORKFLOW_RUN : "executed by"

    WORKFLOW_RUN {
        uuid id PK
        text workflow_type
        text idempotency_key "unique with workflow_type"
        text partition_key
        jsonb input
        text status
        int current_step
        timestamptz created_at
    }
    STEP_RUN {
        uuid workflow_id PK
        int step_index PK
        text status
        jsonb output
        text last_error
    }
    TASK {
        bigint id PK
        uuid workflow_id FK
        int step_index
        text kind "EXECUTE or COMPENSATE"
        text partition_key
        timestamptz run_at "indexed"
        bigint lease_token "fencing token"
        text lease_owner
        int attempt
    }
    STEP_ATTEMPT {
        bigint id PK
        uuid workflow_id
        int step_index
        text kind "EXECUTE or COMPENSATE (V5, ADR 0032)"
        int attempt
        text worker_id
        text outcome
        timestamptz started_at
        timestamptz finished_at
    }
    TENANT {
        uuid id PK
        text name "unique, ignoring case (ADR 0021)"
        text status "ACTIVE or SUSPENDED"
    }
    API_KEY {
        uuid id PK
        uuid tenant_id FK
        text key_id "unique, the public part"
        bytea secret_hash
        timestamptz expires_at
        timestamptz revoked_at
        timestamptz last_used_at
    }
    RATE_LIMIT_BUCKET {
        uuid tenant_id PK
        text limit_name PK "ingest or management"
        float tokens
        timestamptz updated_at
    }
    TENANT_RATE_LIMIT {
        uuid tenant_id PK
        text limit_name PK "ingest or management"
        float rate "tokens per second"
        int burst
    }
    ENDPOINT {
        uuid id PK
        uuid tenant_id FK
        text url
        text event_types "array"
        boolean enabled
    }
    ENDPOINT_SECRET {
        uuid id PK
        uuid endpoint_id FK
        bytea secret
        text secret_format "PLAINTEXT now, AES_GCM_V1 later"
        timestamptz expires_at "null while current"
    }
    ENDPOINT_CIRCUIT {
        uuid endpoint_id PK
        text state
        int consecutive_failures
        int openings "consecutive openings, for doubling"
        timestamptz open_until
        bigint probe_token
    }
    EVENT {
        uuid id PK "the stable event ID"
        uuid tenant_id FK
        text event_type
        bytea payload "exact bytes received"
        text idempotency_key "unique with tenant_id"
        bytea request_hash
        timestamptz created_at
    }
    DELIVERY {
        uuid id PK
        uuid event_id FK
        uuid endpoint_id FK
        uuid tenant_id
        uuid workflow_id FK
        text status
        uuid replay_of "null unless a replay"
        timestamptz requeued_at "max-age restarts here, ADR 0024"
    }
    DELIVERY_ATTEMPT {
        bigint id PK
        uuid delivery_id FK
        int attempt_no
        timestamptz started_at
        int duration_ms
        int http_status
        text error
        text response_snippet "truncated"
    }
```

Notes on the less obvious columns:

- **`task` is the hot table.** Rows are inserted when work becomes pending and deleted when it finishes, so the table stays as small as the backlog. History lives in `step_run` and `step_attempt`, which only grow. Keeping the queue separate from the history keeps the claim query fast. Constant inserts and deletes create dead rows that PostgreSQL's autovacuum must clean up; whether its defaults keep up is something we measure under load rather than assume.
- **`event.payload` is `bytea`, not `jsonb`.** `jsonb` reorders keys and drops whitespace. We must send the receiver exactly the bytes the tenant sent, and sign exactly those bytes, so we store them untouched.
- **`event.request_hash`** detects a client reusing an idempotency key with a different body (section 6.2).
- **`delivery.status`** is a copy of the delivery workflow's status. It is written in the same transaction as the engine's state change (the completion hook in section 5.1), so the two cannot disagree, and webhook queries never read engine tables directly.
- **`step_attempt` and `delivery_attempt` rows are written when an attempt starts**, then updated when it finishes. If a worker dies mid-attempt, the row remains with no outcome. That is the honest record: the attempt happened, and its result is unknown (S-8). A Defer (section 5.1) is not an attempt and writes no attempt row, so an endpoint whose circuit stays open for a day doesn't create a row every open period. History per step is therefore bounded by `max_attempts`, and history over time is bounded by retention (D14).
- **`event.event_type`** is a label the tenant gives each event to say what happened, such as `invoice.paid` or `user.created`. Each endpoint lists the types it wants (`endpoint.event_types`) or `*` for all, and ingest fans an event out only to endpoints subscribed to its type. Types are free-form but validated (lowercase letters, digits, `.`, `_` and `-`, up to 64 characters). A per-tenant catalogue of allowed types and prefix wildcards such as `invoice.*` are possible later, not planned.
- **`delivery.workflow_id` is a soft reference, not a foreign key.** A foreign key from webhook tables into engine tables would couple the two modules' schemas and make each module's retention job (D14) depend on the other's delete order.

## 5. Engine

### 5.1 Defining a workflow (F-20)

A workflow type is a name plus an ordered list of steps, registered in Java code at startup. Each step has:

- a **handler**: code that receives the workflow input and earlier steps' outputs, and returns a result;
- a **retry policy** (D3) and an **execution timeout** (an attempt that runs longer is interrupted and treated as Retry; a result the handler returns within a short grace after the interrupt is recorded with its hook, [ADR 0023](adr/0023-record-a-timed-out-handlers-own-result.md));
- optionally a **compensation** handler (sagas, D5) and a **delay** before it runs (F-11, D4).

A handler's result tells the engine what to do next:

| Result | Meaning | What the engine does |
|---|---|---|
| Completed(output) | The step succeeded. | Save the output, then create the next step's task, or mark the workflow completed. |
| Retry(error) | Transient failure, such as a timeout. | If attempts remain, set `run_at` to now plus a backoff. Otherwise treat as Fail. |
| Fail(error) | Permanent failure, such as an HTTP 400. | No more attempts: compensate (if the workflow has compensations) or dead-letter. |
| Defer(until) | "Not now, and not a failure." Used when an endpoint's circuit is open. | Set `run_at` to `until`. The attempt is not counted and no attempt row is written. |

An exception thrown by a handler counts as Retry. A handler that knows a failure is permanent returns Fail.

> **Changed in Phase 3 (2026-12-03).** The first version said "unless its type is marked non-retryable". That marking was never built: every exception counts as Retry, and a permanent failure is returned as `Fail`, as `DeliveryStep` does for a refused destination or a disabled endpoint.

> **Changed in Phase 3 (2026-12-03) ([ADR 0033](adr/0033-a-thrown-exception-is-an-attempt-without-a-result.md)).** The Retry an exception becomes carries no hook, so the engine counts it as an attempt *without a result*. If it ends the last attempt, the engine calls the handler's `onAttemptsExhaustedWithoutResult` in the transaction that dead-letters the run or starts compensating it, as it already did after a crash (S-11) or a timeout with no result (ADR 0023). Before this, a delivery whose last attempt threw stayed `PENDING` or `RETRYING` while its run was dead-lettered.

A handler can also attach a **completion hook**: a callback that the engine runs inside its own result-recording transaction, and that is told what the engine decided (completed, retry scheduled, or dead-lettered). This is how the webhook service updates its own tables atomically with the engine's state change without the engine knowing about those tables. It is also how a step makes its own database writes exactly once: they commit if and only if the step's result commits.

The engine gives each step a stable **idempotency key** derived from workflow ID and step index. It is the same on every retry, so a step that calls an external system can pass it along and let that system drop repeats.

### 5.2 Task lifecycle

```mermaid
stateDiagram-v2
    [*] --> Due: inserted (run_at = now, or later if delayed)
    Due --> Leased: claimed, token + 1, run_at = now + lease
    Leased --> Leased: heartbeat, run_at = now + lease
    Leased --> Due: lease expired (worker crashed or stalled)
    Leased --> Due: Retry, run_at = now + backoff
    Leased --> Due: Defer, run_at = until
    Leased --> [*]: Completed or Fail, row deleted
```

"Due" and "Leased" are not stored states. Both are the same row, and the only difference is whether `run_at` has passed. That is what keeps the claim query to a single indexed condition.

### D2. Claiming work: leases, heartbeats and fencing (F-2, F-3, S-1 to S-3)

**Problem.** Several workers poll the same table. Each due task must go to exactly one of them at a time. If that worker dies, the task must return. If the worker only *looks* dead and comes back, its late result must be rejected.

**Recommended mechanism.**

Claim, as one short transaction:

```sql
UPDATE task t
SET    lease_token = t.lease_token + 1,
       lease_owner = :worker_id,
       run_at      = now() + :lease_duration,
       attempt     = t.attempt + 1
FROM  (SELECT id
       FROM   task
       WHERE  run_at <= now()
       ORDER  BY run_at
       LIMIT  :free_slots
       FOR UPDATE SKIP LOCKED) due
WHERE  t.id = due.id
RETURNING t.id, t.workflow_id, t.step_index, t.kind, t.attempt, t.lease_token;
```

`FOR UPDATE` locks the selected rows until the transaction commits. `SKIP LOCKED` tells another worker running the same query at the same moment to skip rows already locked instead of waiting for them. Two workers therefore never claim the same row, and neither blocks the other (S-3). The lock lasts only for this short transaction. After commit, it is the moved `run_at` (the lease) that keeps the task away from other workers.

**Why both `run_at` and `SKIP LOCKED`?** They protect different moments. `run_at` hides a task *after* the claim commits. The row lock protects the claim *itself*: when workers A and B run the claim at the same instant, neither has committed yet, so both still see task 42 as due.

| Claim written with | What happens when A and B race for task 42 |
|---|---|
| No row lock | Both update row 42 and both believe they own it. Fencing rejects one at completion, but only after both have sent the HTTP request, so under load nearly every race becomes a duplicate delivery. |
| `FOR UPDATE` | B waits for A to commit, sees 42 is no longer due and drops it. Correct, but workers queue behind each other. |
| `FOR UPDATE SKIP LOCKED` | B skips 42 at once and takes 43. Correct and no waiting. |

Compare-and-set without locks (`UPDATE ... WHERE id = :id AND lease_token = :seen`) is also correct, but busy workers all pick the same oldest rows and most of their updates fail, wasting round trips.

**Why heartbeats?** They let the lease stay short while a step runs long. Without them the lease must be longer than the slowest step, or a healthy worker loses its task mid-step, and then crash recovery takes as long as the slowest step. With them the lease can stay at about 30 s: a worker running a ten-minute step keeps extending it, and a dead worker's tasks come back about 30 s after its last heartbeat. A failed heartbeat (zero rows) also tells the worker early that it has lost the task. Heartbeating every lease/3 tolerates two missed heartbeats (a GC pause or a database blip) before the lease expires. Webhook deliveries alone would not need heartbeats, because their HTTP timeout is shorter than the lease; heartbeats are what make the engine work for long steps in general (F-3). A heartbeat proves the process is alive, not that the step is making progress, which is why each step also has an execution timeout (section 5.1).

Heartbeat, every lease/3 for each task in flight (batched into one statement per worker):

```sql
UPDATE task SET run_at = now() + :lease_duration
WHERE  id = :id AND lease_token = :token;
```

Zero rows updated means the lease was lost. The worker stops treating the task as its own and records nothing.

Recording a result is fenced the same way. For example, on success:

```sql
DELETE FROM task WHERE id = :id AND lease_token = :token;
-- zero rows: another worker owns this task now, so roll back and discard the result
```

followed, in the same transaction, by saving the step output, creating the next task (or completing the workflow) and running the completion hook.

**Options considered.**

1. **`SKIP LOCKED` claim + lease in `run_at` + heartbeat + fencing token (recommended).** Uses only PostgreSQL. Crash recovery is automatic and costs nothing extra. Stale writers are rejected by a plain `WHERE` clause.
2. **Hold the row lock for the whole step.** `SELECT ... FOR UPDATE`, run the step, commit. Simple, and a crash releases the lock. Rejected: it keeps a transaction and a connection open during the HTTP call, which breaks idea 4, caps concurrency at the pool size, and long transactions get in the way of autovacuum.
3. **PostgreSQL advisory locks.** Rejected for the same reason: the lock belongs to a database session, so each task in flight pins a connection.
4. **A single dispatcher process that assigns work.** Rejected: it becomes a single point of failure and needs leader election.
5. **`LISTEN/NOTIFY` instead of polling.** Not a replacement, because notifications are not stored, so one sent while a worker is down is lost. It could later be added *on top of* polling to cut idle latency. Not planned now.
6. **Redis or a broker.** Out of scope, and it would split the source of truth.

**Consequences.** Recovery time after a crash is at most one lease duration plus one poll interval, which can be stated exactly from configuration. A shorter lease means faster recovery, but a long GC pause or slow network is more likely to expire a healthy worker's lease and cause a duplicate run. Every claim counts as an attempt, so a step that crashes its worker every time still reaches the retry limit and gets dead-lettered instead of looping forever (S-11).

### 5.3 Executing a step: two short transactions

```mermaid
sequenceDiagram
    participant W as Worker
    participant DB as PostgreSQL
    participant R as Receiver
    W->>DB: T1 claim (UPDATE ... SKIP LOCKED), commit
    W->>DB: T2 insert attempt row (outcome unknown), commit
    W->>R: HTTP POST (no transaction open)
    R-->>W: 2xx / error / timeout
    W->>DB: T3 fenced DELETE task + save result + completion hook, commit
    Note over W,DB: if T3 matches zero rows, the lease was lost and everything rolls back
```

Workers run each step on a Java 21 **virtual thread**. Virtual threads are lightweight threads managed by the JVM rather than the operating system, so thousands can sit waiting on network calls cheaply. A per-worker limit (`max_in_flight`) bounds the work, and the claim asks only for as many tasks as there are free slots. Because no transaction is open during the HTTP call, the database connection pool can stay small. See D13 for the alternatives.

When idle, a worker backs off its polling (for example from a short interval up to a configured maximum) to avoid hammering the database. It returns to the short interval as soon as a claim returns work. Timer precision and pickup latency are bounded by the maximum poll interval, which is a configuration value.

**Graceful shutdown (S-6).** On SIGTERM a worker stops claiming. It lets in-flight steps finish within a grace period, then returns any unfinished tasks by setting `run_at = now()` (fenced) without counting the attempt, and exits.

**Database outage (S-7).** Claim, heartbeat and completion errors are caught. The worker backs off and retries without crashing. A result that cannot be recorded is retried until the lease would have expired, then abandoned. If another worker repeats the step, that is the at-least-once duplicate case (S-8), and fencing stops the repeat from corrupting state. The API returns an error (503) instead of 2xx when it cannot commit.

### D3. Retry and backoff policy (F-4, S-4)

**Problem.** After a failure, when should we try again, and when should we stop?

**Recommendation: capped exponential backoff with full jitter.** Before attempt n the delay is a random value between 0 and `min(cap, base × 2^n)`. Exponential backoff gives a struggling receiver more and more breathing room. **Jitter** (the randomness) spreads out retries that would otherwise fire at the same instant, for example when an endpoint recovers and thousands of deliveries that failed together all retry together. "Full" jitter picks anywhere from 0 to the cap. AWS's "Exponential Backoff and Jitter" article compared the variants. It found equal jitter the worst, and called the choice between full and decorrelated jitter "less clear", with full jitter doing less work but taking slightly longer. We pick full jitter because it is the simpler of the two to explain and test.

`base`, `cap` and `max_attempts` are per-step settings with configured defaults. Chaos tests use small values so they finish quickly.

The retry's due time is the task's `run_at`, so it is stored durably and survives restarts (F-4).

**Webhook classification.**

| Outcome | Classified as |
|---|---|
| Connection error, timeout, HTTP 408, 429, 5xx | Retry |
| Other 4xx | Fail (dead-letter now. The tenant can fix the endpoint and use replay) |
| 2xx | Completed |
| Redirect (3xx) | Fail. We don't follow redirects (section 6.5) |

> **Changed in Phase 2 (2026-11-13).** The owner chose the Standard Webhooks behaviour: every non-2xx response, 3xx and 4xx included, is retried until `max_attempts` and then dead-lettered. Redirects are still not followed. [ADR 0005](adr/0005-retry-with-capped-exponential-backoff-and-full-jitter.md) is the record. The table above shows the Phase 1 rule.

**Options considered.** Fixed delay (simple, but hammers a struggling receiver); exponential without jitter (synchronised retry storms); equal jitter (the article's worst performer); decorrelated jitter (comparable to full jitter, but each delay depends on the previous one, which is harder to explain and test); honouring `Retry-After` headers on 429 and 503 (useful, but deferred; it is first on the cut line).

### 5.4 Dead-letter queue and requeue (F-5)

When a step fails permanently and there is nothing to compensate, the workflow becomes `DEAD_LETTERED` and its task is deleted. The dead-letter queue is not a separate table: it is the set of workflows in that status. The engine offers list, inspect (all steps and attempts) and requeue. Requeue sets the workflow back to `RUNNING` and inserts a fresh task for the failed step with its attempt count reset. Tenants reach this through the webhook API (section 6.1).

> **Changed in Phase 3 (2026-11-18).** Requeue resets the step's retry *budget*, not its attempt numbers: attempts carry on from where they stopped, and the limit counts attempts since the last requeue. [ADR 0022](adr/0022-requeue-resets-the-retry-budget-not-attempt-numbers.md) is the record.

### 5.5 Workflow states

```mermaid
stateDiagram-v2
    [*] --> RUNNING
    RUNNING --> COMPLETED: last step completed
    RUNNING --> DEAD_LETTERED: permanent failure, nothing to compensate
    RUNNING --> COMPENSATING: permanent failure, compensations exist
    COMPENSATING --> COMPENSATED: all compensations completed
    COMPENSATING --> DEAD_LETTERED: a compensation exhausted its retries
    DEAD_LETTERED --> RUNNING: requeue (resumes forward)
    DEAD_LETTERED --> COMPENSATING: requeue (resumes compensation)
    COMPLETED --> [*]
    COMPENSATED --> [*]
```

### D4. Delayed steps (F-11, Should)

**Problem.** "Run step 3 two hours after step 2" must work even if every process restarts in between.

**Recommendation: a delayed step is just a task with a future `run_at`.** When step 2 completes, the completion transaction inserts step 3's task with `run_at = now() + delay`. Because it uses the same table, index and claim query, there is no separate scheduler to build, test or crash. The timer fires at most one maximum poll interval after its due time when workers are up. If workers are down, it fires late but it fires (S-12).

**Options considered.** A separate timer table plus a scheduler that moves due timers into the queue (two places to keep consistent; only worth it if the queue lived somewhere else); an in-memory scheduler (lost on crash, which fails the requirement); the `pg_cron` extension (needs an extension that the stock PostgreSQL image may not include, and is built for periodic jobs rather than one timer per workflow).

> **Built in Phase 3 (2026-11-29), M7 slice 1, as ADR 0006 decided.** The details it left open:
>
> - **The delay is fixed per step** (`StepDefinition.delay`, default zero), as section 5.1 describes. A delay chosen at run time by the previous step's result, such as "wait until the trial ends", isn't built. It would be a new `StepResult` variant and is left for when a workflow needs it.
> - **It applies whenever a step is first scheduled,** including the first step when the workflow starts (section 5.2: "inserted (run_at = now, or later if delayed)"), and is measured from that transaction's `now()`.
> - **It applies once.** A retry waits for its backoff only, and a requeue makes the step due at once: the delay was served before the first attempt, and a requeue is an operator asking for it to run now.
> - **No new meter.** `steadyflow.timer.lateness` already covers every claim and measures from `run_at`, so a delayed step's lateness counts from its due time, not from when it was scheduled. It isn't tagged by kind, so the p99 target in requirements section 3 can't be read for delayed steps alone; nothing in this repository measures that target yet.
> - **Tests:** `DelayedStepIT` (scheduling, the first step, retry and requeue) and `DelayedStepWorkerIT`, with real poll loops: a timer scheduled by one worker that then stops is run once by a worker started after it came due, and a timer fires within one maximum poll interval plus a second of slack. The chaos scenario S-12 runs the webhook workflow, which has no delays, so it doesn't exercise timers.

### D5. Sagas: compensation model (F-15, Could)

**Problem.** A workflow books a hotel, then a flight, then charges a card. The charge fails permanently. There is no transaction spanning three external systems, so the earlier steps must be undone explicitly.

**Recommendation: orchestrated, sequential, reverse-order compensation.** On a permanent failure of step k, the workflow moves to `COMPENSATING`. The engine creates a COMPENSATE task for the most recent completed step that has a compensation. When that finishes, it creates one for the next earlier step, and so on. When none remain, the workflow is `COMPENSATED`. Compensations use the same task mechanism, retries and fencing. A compensation that exhausts its retries dead-letters the workflow, because a half-undone saga needs a human. Requeue resumes compensation from where it stopped.

The failed step k itself is not compensated, because it didn't complete (invariant 5 in requirements). Since execution is at-least-once, step k may have partly happened, so handlers must be safe to repeat and compensations must tolerate "nothing to undo".

**Options considered.** Choreography (each service listens for events and undoes its own work; there is no central coordinator, which is the opposite of what an engine provides); compensating in parallel (faster, but loses the reverse-order guarantee); also compensating the failed step (impossible to define in general, so it is left to the handler's own idempotency).

The webhook service has no natural saga. Sagas are shown with an example workflow in the engine's tests, using fake services, which is enough to demonstrate and defend the mechanism.

> **Built in Phase 3 (2026-12-03), M8 ([ADR 0032](adr/0032-saga-compensations-declared-recorded-and-resumed.md)).** As recommended above, with these details settled by ADR 0032:
> - **Declaring.** `StepDefinition.withCompensation(handler, retryPolicy, executionTimeout)`. A `CompensationHandler` gets a `CompensationContext` with the outputs of steps 0 to its own step inclusive, so it can read what to undo, and the key `workflowId:stepIndex:compensate`, which differs from the step's own key.
> - **Starting.** All three kinds of permanent failure start compensation in the transaction that records the failure: `Fail`, running out of retries, and running out of attempts without a result. The engine looks for the nearest earlier step with a compensation. Without one, the run is dead-lettered as before.
> - **Recording.** `step_attempt` has a `kind` column (migration V5), part of its unique key, so a compensation's attempts are numbered from 1 apart from the step's. Step rows go `COMPENSATING`, then `COMPENSATED` or `COMPENSATION_FAILED`.
> - **Resuming.** Requeue reads the current step's status. `COMPENSATION_FAILED` resumes compensating at that step with a fresh budget; anything else retries the step as before.
> - **Telling callers.** Hooks and counters get two new decisions, `COMPENSATING` and `COMPENSATED`.
> - **Retention.** `COMPENSATED` runs are deleted after the completed window.
> - **Tests.** `SagaIT` uses a trip booking: reserve a flight and a hotel (each with an undo), send an email (no undo), then a charge that fails. It covers newest-first order, the failed step not being undone, retries under the compensation's own policy, a failed compensation followed by requeue, a lost lease during a compensation, and 60 sagas under 8 concurrent claimers. `WorkerIT` runs sagas with real workers, and `StepAttemptKindMigrationIT` applies V5 to existing rows.

## 6. Webhook service

### 6.1 API surface

All routes are under `/v1`, scoped to the calling tenant. Another tenant's resource returns 404, not 403, so an ID's existence isn't leaked.

| Method and path | Purpose | Req. |
|---|---|---|
| `POST /v1/endpoints` | Create endpoint. The response includes the signing secret once. | F-7 |
| `GET/PATCH/DELETE /v1/endpoints/{id}` | Read, update (URL, event types, enabled), delete | F-7 |
| `POST /v1/endpoints/{id}/secrets/rotate` | New secret. The old one stays valid for a grace period | security |
| `POST /v1/events` | Ingest an event. `Idempotency-Key` header required. Returns 202 with event ID | F-16 |
| `GET /v1/events/{id}` and `/v1/events/{id}/deliveries` | Event and its delivery statuses | F-18 |
| `GET /v1/deliveries?endpoint_id&status&from&to` | Query deliveries, including dead-lettered ones | F-5, F-18 |
| `GET /v1/deliveries/{id}/attempts` | Delivery log for one delivery | F-18 |
| `POST /v1/deliveries/{id}/requeue` | Requeue a dead-lettered delivery | F-5 |
| `POST /v1/deliveries/{id}/replay` | Re-deliver, same event ID | F-12 |
| `POST /v1/endpoints/{id}/replay` | Replay failed deliveries in a time range | F-12 |

Tenant API-key management (F-19):

| Method and path | Purpose |
|---|---|
| `POST /v1/api-keys` | Create a key, optionally with an expiry. The full key is returned once |
| `GET /v1/api-keys` | List keys: ID, created, expires, last used. Never the secret |
| `DELETE /v1/api-keys/{id}` | Revoke a key. It stops working on the next request |

Operator API (F-22), under `/admin/v1` and authenticated with the operator key:

| Method and path | Purpose |
|---|---|
| `POST /admin/v1/tenants` | Create a tenant and return its first API key |
| `PATCH /admin/v1/tenants/{id}` | Suspend or reactivate, change the rate-limit override |
| `GET /admin/v1/tenants` | List tenants |
| `POST /admin/v1/tenants/{id}/api-keys` | Issue a key to a tenant left with no working key (added in Phase 3, see D6) |

### D6. Authentication and tenant provisioning (F-19, F-22)

**Tenant keys.** Keys look like `sf_<key id>_<secret>` and are sent as `Authorization: Bearer <key>`. The `api_key` table stores the key ID and a SHA-256 hash of the secret part. To authenticate, we look up the key ID, reject it if revoked, expired or its tenant is suspended, hash the presented secret, and compare in constant time (`MessageDigest.isEqual`). A constant-time comparison takes the same time whether the first byte or the last byte differs, so an attacker can't learn the key byte by byte from response times.

A plain fast hash is enough here because the secret is 32 random bytes from `SecureRandom`, not a human password. Slow password hashes like bcrypt exist to make guessing low-entropy passwords expensive, and there is nothing to guess here.

A tenant can hold several keys, which is what makes rotation safe: create a new key, move clients to it, revoke the old one. `last_used_at` is updated at most once a minute per key (remembered in memory), so authentication doesn't add a database write to every request.

> **Settled in Phase 3 (2026-11-23), building F-19 and F-22.**
> - **`last_used_at` without memory.** The authentication query already reads the key's row, so it also returns whether `last_used_at` is older than the interval (`api-keys.last-used-interval`, default 1m), using the database clock. Only then does authentication run an `UPDATE` that repeats the same condition, so two API instances that both see "due" write once between them. This needs no per-instance map, which would need a size cap and would still let each instance write once a minute. The write is best-effort: if it fails, the request still goes ahead and the failure is logged.
> - **Expiry is checked against the database clock on create too.** The `INSERT` only happens if `expires_at > now()`, the same clock authentication compares against, so a key can't be created already expired by the server's reckoning.
> - **Any key can be revoked, including the last active one and the one making the request.** Refusing to revoke the last key would leave a tenant unable to stop a leaked key, and needs a lock against two concurrent revocations. Expiry can leave a tenant with no working key anyway, so the operator gets `POST /admin/v1/tenants/{id}/api-keys` to issue one.
> - **Revoking twice keeps the first revocation time** (`coalesce(revoked_at, now())`), so a retried request changes nothing.
> - **The `PATCH` changes only the status.** Rate-limit overrides got their own routes under `/admin/v1/tenants/{id}/rate-limits` when rate limiting was built.
> - **Suspension blocks the API only.** Deliveries already accepted keep running until they are delivered or dead-lettered. Holding them back too would add a tenant check to every delivery attempt, and is left open (README, known limitations).

**Operator key.** The operator key is supplied through configuration (an environment variable holding its SHA-256 hash, so the plaintext key isn't stored anywhere on the server) and is compared the same way. It only reaches `/admin/v1` routes, and tenant keys never do. This is how tenants are onboarded without a UI.

**Self-service signup (F-24, Could)** would add users, password hashing (a new dependency), login sessions and email verification (an external email provider). It is designed only if we get to it.

Implemented as one servlet filter. **Rejected:** Spring Security, a large dependency for header checks; a plaintext key in the database, which leaks every key if the database leaks; a seed script as the only way to create tenants, which isn't usable for a real operator.

### D7. Idempotency and the outbox (F-16, F-17, S-10)

**Problem.** Clients retry requests. Workers repeat steps. The network loses acknowledgements. Each layer needs its own answer to "what if this happens twice?"

**Recommendation: one answer per layer.**

| Layer | What could repeat | Protection |
|---|---|---|
| Ingest API | Client resends `POST /v1/events` | Unique `(tenant_id, idempotency_key)`. A repeat returns the original event (same ID, 202). The same key with a different body returns 409, detected via `request_hash` |
| Engine start | Webhook service starts the same delivery workflow twice | Unique `(workflow_type, idempotency_key)`, key = `delivery:<event_id>:<endpoint_id>` |
| State transitions | A stalled worker reports late | Fencing token (D2) |
| steadyflow's own effects | A handler's DB writes | Completion hook, which commits with the result (section 5.1) |
| Receiver | Same webhook sent twice (S-8) | At-least-once by design. The stable event ID in the `webhook-id` header lets the receiver deduplicate (F-17) |

**The outbox, and why we don't need a separate one.** The outbox pattern solves this: "I updated my database and must also send a message; if I crash between the two, one happens without the other." The fix is to write the message into an outbox table *in the same transaction* as the update, and have a relay process send it later. In steadyflow the engine's queue is a table *in the same database*, so ingest writes the event, its deliveries, their workflow rows and their first tasks in **one transaction**. The `task` table *is* the outbox, and the workers *are* the relay. A separate outbox table and relay would only be needed if the queue lived in another system, such as Kafka, which is a non-goal.

**Rejected:** "dual write" (commit the event, then enqueue separately), which loses work if the process dies in between.

### 6.2 Ingest flow

```mermaid
sequenceDiagram
    participant C as Tenant client
    participant A as API role
    participant DB as PostgreSQL
    C->>A: POST /v1/events (Idempotency-Key, body)
    A->>A: auth, size check (max 256 KB)
    A->>DB: BEGIN
    A->>DB: INSERT event ... ON CONFLICT (tenant_id, idempotency_key) DO NOTHING
    alt key already used
        A->>DB: SELECT existing event, compare request_hash
        A->>DB: ROLLBACK
        A-->>C: 202 original event ID (or 409 if body differs)
    else new event
        A->>DB: SELECT enabled endpoints subscribed to event_type
        A->>DB: INSERT delivery, workflow_run, first task per endpoint
        A->>DB: COMMIT
        A-->>C: 202 event ID
    end
```

Before the transaction starts, the request passes the tenant's rate limit (D15); a limited request gets 429 and never touches the database. The 202 is sent only after the commit (durability). Fan-out happens inside the ingest transaction: it's simplest, it means "accepted" includes "scheduled", and endpoints per tenant are few at our scale. If measurement shows fan-out pushing ingest latency past target, the alternative is to accept the event with a single "fan-out" task and create deliveries asynchronously. That trades a little first-delivery latency for faster ingest.

### 6.3 The delivery step

A delivery is a one-step workflow, `webhook.delivery`, with input `{delivery_id}` and `partition_key = tenant_id`. The step:

1. Loads the delivery, event, endpoint and current secrets (read only).
2. Checks the endpoint's circuit and bulkhead (D10). If either says no, it returns Defer.
3. Inserts a `delivery_attempt` row with no outcome yet, in a short transaction (so a crash still leaves a trace).
4. Checks the destination against the outbound URL policy (section 6.5), signs (D8) and sends the POST with connect and request timeouts. No transaction is open during this step.
5. Classifies the response (D3) and returns the result. Its completion hook updates the attempt row, `delivery.status` and the circuit state, inside the engine's fenced transaction.

### D8. Signing and replay protection (F-6, F-17)

**Problem.** The receiver must be able to check that a request came from steadyflow, wasn't modified, and isn't an old request that an attacker captured and resent.

**Recommendation: follow the [Standard Webhooks](https://www.standardwebhooks.com/) header scheme.**

- `webhook-id`: the event ID, the same for every attempt and replay.
- `webhook-timestamp`: Unix seconds at send time.
- `webhook-signature`: `v1,<base64 HMAC-SHA256 of "id.timestamp.body">`.

During secret rotation we sign with both current secrets and send both signatures, space-separated, so receivers accept either. The exact format will be checked against the spec text before it goes into the ADR.

> **Settled in Phase 3 (2026-11-23), ADR 0025.** `POST /v1/endpoints/{id}/secrets/rotate` makes a new current secret and caps every older active secret's expiry at `now() + grace`, never extending one. The grace defaults to, and may not exceed, `secrets.rotation-grace` (24h); `grace_seconds: 0` ends the older secrets at once, for a leaked secret. At most `secrets.max-active` (3) secrets may be active after a rotation, so a rotation retried after a lost response keeps the receiver's secret valid without the header growing without bound. The rotation runs in one transaction holding the endpoint's row lock, so concurrent rotations can't leave two current secrets.

**How it protects.** HMAC proves the sender knows the secret and the body wasn't changed. Including the timestamp in what is signed means an attacker can't change the timestamp, so the receiver can reject anything older than 5 minutes. Including the ID means the receiver can drop repeats within that window. A replay sends a *new* timestamp and signature but the *same* ID, so a receiver that already processed the event still deduplicates it.

**Options considered.**
- A custom scheme, such as Stripe-style `t=...,v1=...`. It works equally well, but a published spec is easier to defend and receivers can use existing verification libraries.
- Asymmetric signatures (Ed25519): receivers hold only a public key, which is nicer, but requirements specify HMAC and it adds key-management work.
- Signing only the body: allows replaying old requests, so rejected.

### D9. Storing signing secrets

**Problem.** Unlike API keys, signing secrets can't be hashed: we need the original to compute HMACs.

**Options.**
1. **Store plaintext in PostgreSQL, documented as a known limitation (recommended for v1).** Anyone with database access can read the secrets. External secrets management is a non-goal.
2. **Encrypt with AES-GCM (JDK built-in) using a master key from an environment variable.** A database dump alone is useless. Cost: master-key handling and rotation, and more code on the delivery path.

**Decided by the owner (2026-11-12): option 1 now, option 2 if time permits.** To keep that later move small and backward compatible, each secret row carries a `secret_format` column from the start (`PLAINTEXT`). Moving to encryption then means: new secrets are written as `AES_GCM_V1`, the code that reads secrets handles both formats, and a one-off job re-encrypts the old rows. Nothing has to change at once, and receivers see no difference. The limitation is written up in the README and the ADR.

### D10. Circuit breaker and bulkhead (F-8, S-5)

**Problem.** An endpoint that is down, or that hangs until timeout, wastes worker capacity and delays deliveries to healthy endpoints.

**Circuit breaker (recommended design).** One `endpoint_circuit` row per endpoint, shared by all workers:

```mermaid
stateDiagram-v2
    [*] --> CLOSED
    CLOSED --> OPEN: N consecutive failures
    OPEN --> HALF_OPEN: open_until passed, one worker wins the probe
    HALF_OPEN --> CLOSED: probe succeeded
    HALF_OPEN --> OPEN: probe failed, open longer (doubling, capped)
```

- *Closed*: deliver normally. *Open*: don't call the endpoint, and Defer deliveries to `open_until` plus jitter. The attempt is not counted, so a long outage doesn't burn through retries. *Half-open*: let exactly one trial request through.
- Exactly one worker gets the probe: it claims it with a conditional `UPDATE ... WHERE state = 'OPEN' AND open_until <= now()` that bumps `probe_token`, and only one worker's update matches.
- Failures are timeouts, connection errors, 5xx and 429. Other 4xx mean the endpoint is up, so they don't count.
- **Avoiding a hot row**: successes write only when `consecutive_failures > 0`, so a healthy endpoint's circuit row is almost never written.

**Bulkhead.** A circuit opens only after N failures. Until then, a hanging endpoint could still tie up every worker slot for a full timeout each. A bulkhead (named after the walls that stop one flooded compartment from sinking a ship) caps in-flight requests *per endpoint per worker* (in memory, configurable). Excess deliveries are deferred briefly without counting an attempt. One bad endpoint can occupy at most that many slots per worker.

**Options considered.**
1. **Shared state in PostgreSQL, hand-written (recommended).** Consistent across workers, survives restarts, queryable for an API or metrics. It is only a few dozen lines of state machine.
2. **In-memory breaker per worker, e.g. Resilience4j.** No database writes, but each worker learns about the failure separately (N workers mean N times the failed calls and N probes), the state is lost on restart, and it's another dependency.
3. **Redis.** Out of scope.

> **Clarified in Phase 3 (2026-11-20).** Details the design left open, settled while building M4. They change no decision in ADR 0012:
> - The row also stores `openings`, the number of times in a row the circuit has opened without closing. The open period is `open_base x 2^(openings - 1)`, capped at `open_cap`.
> - Claiming the probe also moves `open_until` forward by `probe_lease`. While HALF_OPEN, `open_until` is when the probe's claim lapses, so a probe whose worker died doesn't hold the circuit half-open forever: another worker can claim it with a new `probe_token`, and only the outcome carrying the current token may close or reopen the circuit.
> - Deliveries arriving while a probe is in flight are deferred briefly (`defer_jitter`), not until the claim lapses, so they follow quickly once the probe succeeds.
> - The bulkhead slot is taken before the circuit is asked, so a worker that wins the probe always has a slot to send it with.

> **Changed in Phase 3 (2026-11-21), ADR 0024.** Deferral had no upper bound, so a delivery behind a circuit that never closed was deferred forever and never reached the dead-letter queue. A delivery that would be held back (open circuit or full bulkhead) once it is `delivery.max_age` old, counted on the database clock from `coalesce(requeued_at, created_at)`, now fails instead and is dead-lettered. Deferrals are never scheduled past that deadline. A delivery that can be sent is sent however old it is, so retries keep their own budget.

**Known cost.** While a circuit is open, its deferred tasks are claimed, deferred and claimed again roughly once per open period. With a large backlog for one dead endpoint, that is wasted claim work. If load tests show this matters, the fix is to let the claim query skip tasks whose gate is closed: a generic "gate key" on tasks, which the engine can support without knowing what an endpoint is. Not built unless measured.

> **Changed in Phase 3 (2026-12-01), [ADR 0030](adr/0030-spread-deliveries-held-by-an-open-circuit.md).** The M7 slow-endpoint load scenario measured the cost above, and it was larger than the claim work alone. Every delivery held by an open circuit was deferred to `open_until` plus `defer_jitter`, so they all came due within the same 5 s, at every probe and when the circuit closed. Their `run_at` was older than any new task's, so oldest-first claiming served them before healthy deliveries. Healthy endpoints' p95 was 1.73× its control value, against a target of 1.2×. A delivery held by an OPEN circuit is now deferred to a random time in `[open_until, open_until + the current open period]`, and `defer_jitter` is kept for the short waits while a probe is in flight. With that, the ratio was 0.98 in three runs. The churn remains, now spread out, and the gate key stays the next step if it ever matters. The cost is a slower recovery for the failing endpoint: its backlog comes back over up to one open period. The diagram in section 7 shows the Phase 1 rule.

### 6.4 Replay (F-12)

- **Single delivery**: creates a new `delivery` row (`replay_of` = original) and a new delivery workflow keyed by the replay request. The event ID is unchanged.
- **Range replay** (endpoint, time range, status filter): selects matching deliveries and creates replays in batches, each in its own transaction. This is first on the cut line; single replay stays.
- **Requeue** (section 5.4) differs from replay: it resumes the same dead-lettered workflow, while replay starts a new delivery.

> **Built in Phase 3 (2026-11-30), M7 slice 2, single delivery ([ADR 0028](adr/0028-replay-a-single-delivery-as-a-new-delivery.md)).** "Keyed by the replay request" means a required `Idempotency-Key`, used as the engine run's key, `replay:<delivery id>:<key>`. Only a DELIVERED or DEAD_LETTERED delivery to an enabled endpoint can be replayed. A replay locks the event `FOR KEY SHARE`, then the delivery `FOR UPDATE`, which is retention's order, so it waits for a requeue or a deletion in progress and sees its result, and it can't deadlock with retention. `ReplayIT` shows the deadlock when the event lock is removed. Migration V8 adds a partial index on `replay_of`. Without it, the foreign key check made every delivery that retention deleted scan the table, which was already true before replay. Range replay is the next part.
>
> **Built in Phase 3 (2026-12-01), M7 slice 3, range replay ([ADR 0029](adr/0029-range-replay-as-a-paced-background-workflow-with-a-cursor.md)).** The request records a job in a new table, `webhook.range_replay` (migration V9, not in the section 4 diagram), and starts a `webhook.range-replay` engine run. That run replays one batch per step execution and defers while batches are full, as retention does, with a configurable pause between batches because replays share the one task queue. The job row holds a keyset cursor, written in the same transaction as the batch's replays, so a batch that runs again starts after the last committed one. "Matching" means the latest delivery of each event to the endpoint has the status, so replaying a window twice doesn't send twice. The window ends at the request's creation time at the latest. Each delivery is locked as in ADR 0028, and is also checked to still be the latest after the lock, which serializes two range replays.

### D11. Tenant fairness (S-9 Must, F-14 Could)

**Problem.** Tenant A sends a burst of 100,000 events. Tenant B sends one. With plain oldest-first claiming, B's event waits behind all of A's.

**What the Must already gets for free.** Oldest-first ordering by `run_at` can't *starve* anyone. B's task has a fixed `run_at`, every new task has a later one, so B's task only moves forward and is eventually claimed. That satisfies S-9 (no indefinite blocking). It doesn't stop B from waiting a long time, which is what F-14 asks for.

> **Measured in Phase 3 (2026-12-01), M7.** The k6 `noisy-tenant` scenario showed both halves of this. Every quiet tenant's event was delivered in every run. When one tenant sent 25× a quiet tenant's rate for 30 s, the quiet tenants' p95 rose from about 100 ms to 5.92 s (median of 3 runs), until the backlog cleared. The numbers are in the README under "Measured results".

> **Changed in Phase 3 (2026-12-02), ADR 0031.** The `partition` table below was not built. The `LATERAL` test confirmed that `FOR UPDATE SKIP LOCKED` works inside `LATERAL`, but it also showed that idle tenants fill a least-recently-served window and that one task per partition caps a lone busy tenant. The claim instead finds the partitions with due work by skipping along the existing `(partition_key, run_at)` index, one entry per partition with a task, and splits each claim's free slots evenly between them in rotation. The slots left go to the oldest due tasks. Each worker keeps its rotation cursor in memory. A first version that took one task per partition per claim was measured and replaced, and a full worker no longer backs off as if idle. Measured with the 25× burst: quiet tenants' p95 1.40× control (median of 3 runs), against 59.5× with oldest first. The README has the runs, including two unexplained `many-tenants` stalls.

**Recommendation for F-14: claim per partition, round-robin.** Keep a small `partition` table (one row per `partition_key`, added when a workflow starts) with a `last_served_at` column. The claim query visits partitions in least-recently-served order and takes at most a few due tasks from each:

```sql
SELECT t.id
FROM  (SELECT key FROM partition ORDER BY last_served_at LIMIT :partitions) p
CROSS JOIN LATERAL (
       SELECT id FROM task
       WHERE  partition_key = p.key AND run_at <= now()
       ORDER  BY run_at
       LIMIT  :per_partition
       FOR UPDATE SKIP LOCKED) t;
```

With an index on `(partition_key, run_at)`, each probe is a short index lookup. The cost grows with the number of tenants (at most about 50), not with the size of the backlog. Whether PostgreSQL accepts `FOR UPDATE SKIP LOCKED` inside a `LATERAL` subquery, and how it performs, will be verified with a test before this becomes an ADR.

**Options considered.** A separate worker pool per tenant (doesn't scale to 50 tenants, and capacity sits idle); grouping or window clauses in the claim query (PostgreSQL doesn't allow row-locking clauses with `GROUP BY`, `HAVING` or `WINDOW`, or wherever result rows can't be traced to single table rows); weighted fair queuing (more than this project needs).

**At thousands of tenants this approach breaks down.** Each claim still probes only `:partitions` tenants, but most tenants are idle at any moment, so round-robin over all of them wastes most probes, and updating `last_served_at` on every claim causes write contention. The design that scales is a **ready-tenant queue**: a table holding one row per tenant that currently has due work, with a `ready_at` time. A worker claims a tenant row with `SKIP LOCKED`, takes up to K of its tasks, then moves the tenant to the back of the line. Idle tenants aren't in the line, so cost follows the number of *active* tenants, not the total. The price is keeping that table accurate on every task insert, with a busy tenant's row becoming a contention point. This is documented, not built, because the approved scale is 10 to 50 tenants.

**Rate limiting reduces how much fairness has to do.** With per-tenant ingest limits (D15), no tenant can build an unbounded backlog, so plain oldest-first claiming already gives *bounded* unfairness: the most a quiet tenant waits behind is what the other tenants' limits allow. Oldest-first plus rate limits covers the Must. Round-robin (or the ready-tenant queue at larger scale) is the F-14 Could.

### 6.5 Outbound URL policy (SSRF)

**SSRF** (server-side request forgery) is when an attacker registers an "endpoint" such as `http://169.254.169.254/` or `http://localhost:5432/`, getting our server to make requests into our own network. The policy:

- Only `http` and `https` URLs.
- Resolve the hostname and reject the address if it is loopback, private, link-local or unspecified. This covers IPv4 private ranges, IPv6 unique-local addresses (`fc00::/7`, which `InetAddress.isSiteLocalAddress` does not cover, so we check it explicitly) and carrier-grade NAT (`100.64.0.0/10`).
- Check when the endpoint is saved, and again before each send (DNS can change).
- Don't follow redirects (the JDK HTTP client's default is never to follow them; to verify). Cap how much of the response body is read.
- An allowlist setting lets local development and tests reach the test receiver on the Docker network.

> **Settled in Phase 3 (2026-11-23), the ADR 0018 spike.** ADR 0018 asked whether Spring Boot 4.1's `InetAddressFilter` blocks a host that resolves to a private address *at connection time*. Reading its source and running it says no. For the JDK client it is a `ProxySelector` (`JdkFilteredProxySelector`) that calls `InetAddress.getByName(host)` itself before the request; the client then resolves again in `HttpRequestImpl.getAddress` when it connects. A test resolver that answered a public address to the first lookup and 127.0.0.1 to later ones got a filtered request through to a local server once the JVM's DNS cache was off, exactly as it got past our own check. With the default cache (30 s) both the filter and our check held, because the client reused the checked answer. So option 2 doesn't replace our pre-send check, no dependency is added, and the decision in ADR 0018 stands. The spike ran outside the build, against the downloaded `spring-boot-http-client` 4.1.2 jar. It also confirmed that the filter checks only the first address; ours checks all of them.
>
> Details settled while building:
> - Addresses are judged on their resolved bytes, never on the URL text. `http://2130706433/` is a valid `java.net.URI` host, and the JDK client would connect to 127.0.0.1 with it. `http://127.1/` has no host for `java.net.URI`, so it is refused as "url has no host".
> - Also refused: `0.0.0.0/8`, multicast, broadcast, and NAT64 (`64:ff9b::/96`) addresses that wrap a refused IPv4 address. IPv4-mapped IPv6 (`::ffff:10.0.0.1`) needs no rule: Java returns it as the IPv4 address.
> - The allowlist takes address ranges and hostnames. An allowlisted hostname is not resolved. Compose allowlists only `receiver`, not the Docker network, so the database still can't be a webhook target.
> - On save, the check runs before the transaction, because a DNS lookup is a network call. A host that doesn't resolve is refused on save. Before sending, a host that doesn't resolve is left to the HTTP client, which fails and retries normally; only a refused address dead-letters the delivery.

**Known limitation.** A gap remains between our DNS check and the HTTP client's own lookup, so a hostile DNS server could return a safe address to the check and a private one to the client (DNS rebinding). Closing it means connecting to the checked IP directly, which the JDK client makes awkward. This is documented as a limitation in v1. Spring Boot 4.1's release notes mention an `InetAddressFilter` that can block outgoing requests to unwanted addresses; whether it applies to the client we build, and whether it checks the address actually connected to, is checked in Phase 2 because it could close this gap.

### D15. Rate limiting (F-21, S-13)

**What is limited.** Per tenant: `POST /v1/events` and the management API, each with its own limit. Per client address: failed authentication, checked before the key is looked up, to slow down key guessing and noisy misconfigured clients. A limited request gets 429 with `Retry-After`.

**Algorithm: token bucket (proposed).** Each tenant has a bucket that refills at R tokens per second up to a capacity B. Each request takes one token, and an empty bucket means 429. B allows short bursts, R caps the sustained rate, and the bucket is a few numbers per tenant. The alternatives: a fixed window counter (simple, but allows twice the limit around a window boundary); a sliding window log (exact, but stores every request time); leaky bucket (smooths output rather than limiting input, which is the wrong tool for an API).

**Where the bucket state lives (Q-12, decided 2026-11-12).** steadyflow runs one API instance today, but the owner wants limits that stay correct if the API is later scaled to several instances. That rules out in-memory buckets for tenant limits, because with K instances each would allow the full limit.

- **Tenant limits: one PostgreSQL row per tenant and limit** (`rate_limit_bucket`). A single atomic statement refills the bucket for the time elapsed since its last update, using the database clock, and takes a token only if one is available:

  ```sql
  INSERT INTO rate_limit_bucket AS b (tenant_id, limit_name, tokens, updated_at)
  VALUES (:tenant, :limit, :burst - 1, now())
  ON CONFLICT (tenant_id, limit_name) DO UPDATE
  SET    tokens     = LEAST(:burst, b.tokens + :rate * EXTRACT(EPOCH FROM now() - b.updated_at)) - 1,
         updated_at = now()
  WHERE  LEAST(:burst, b.tokens + :rate * EXTRACT(EPOCH FROM now() - b.updated_at)) >= 1
  RETURNING b.tokens;
  -- no row returned: the bucket is empty, answer 429
  ```

  It runs as its own short statement before the ingest transaction, so the row lock is held for one statement, not for the whole ingest. Every API instance shares the same rows, so limits stay exact however many instances run. If PostgreSQL is down, ingest is down anyway, so this adds no new failure mode. `Retry-After` is computed from the configured refill rate.
- **Failed-authentication limit per client address: in memory**, in a bounded map that forgets old entries. Putting attacker-chosen keys (addresses) into PostgreSQL would let an attacker drive database writes, and this throttle exists to slow guessing, so being approximate across instances is acceptable.

**Options considered.**
1. **In memory per API instance**: fastest and simplest, but wrong with several instances. Kept only for the failed-authentication limit.
2. **PostgreSQL row per tenant (chosen)**: exact across instances, no new infrastructure. The cost is one extra write per request, and all of one busy tenant's requests take turns on its row. The noisy-tenant load test measures whether that row becomes a bottleneck.
3. **PostgreSQL with token leasing**: each instance takes a batch of tokens and spends them locally, cutting writes by the batch size at the price of more code and slight under-admission. This is the first step if option 2's contention is measured to matter.
4. **Redis with a Lua token-bucket script**: the common industry choice, fast and exact. Rejected for now: a new container, a client dependency and a new failure mode (allow or block requests when Redis is down) cost about half a day to a day, and option 2 already meets the multi-instance need. Rate-limit counters are throwaway data, so Redis would not conflict with "PostgreSQL is the single source of truth". A new ADR can adopt it if measurement shows the need.
5. **Reverse proxy limits (nginx)**: no knowledge of tenants or per-tenant overrides. Rejected.

The limiter sits behind a small `RateLimiter` interface. Tests need a fake with a controllable clock, and option 3 or 4 can later replace the implementation without touching callers.

> **Clarified in Phase 3 (2026-11-21).** Details the design left open, settled while building M4. They change no decision in ADR 0017:
> - **Which limit a request spends.** `POST /v1/events` spends `ingest`. Every other `/v1` request, reads included, spends `management`. The operator API isn't tenant-limited.
> - **Overrides** live in their own table, `tenant_rate_limit` (rate and burst per tenant and limit), instead of the single `rate_limit_override` column first drawn on `tenant`, because each limit has two numbers. They are read on every limited request, not cached, so a change applies at once on every instance. The operator sets them with `PUT /admin/v1/tenants/{id}/rate-limits/{limit}`.
> - **Where the check runs.** The tenant limit runs in a Spring MVC interceptor: after authentication has set the tenant, before the controller opens the ingest transaction. Its database errors therefore reach the same handler as a controller's (503 during an outage, S-7). The failed-authentication throttle runs inside the authentication filter, because it must act before the key is looked up. A request with no key, or a wrong one, counts as a failure; a suspended tenant's valid key does not.
> - **`Retry-After`.** For a tenant bucket it is `ceil(1 / rate)`: a refused bucket holds less than one token, so that is an upper bound, and it needs no second query. The in-memory throttle knows its level, so it gives the exact wait. Both are at least 1 second.
> - **Trusted proxies.** Tomcat's `RemoteIpValve` (`server.forward-headers-strategy=native`, `server.tomcat.remoteip.internal-proxies`) decides when `X-Forwarded-For` is believed. It is off by default, so the client address is the TCP peer and the header can't be used to dodge the throttle. Built-in and well tested, so no hand-written parsing.
> - **The address map** is a least-recently-used map capped at `ratelimit.auth_failure_max_addresses`. An address whose bucket has refilled is dropped.

### 6.6 Test receiver

A small HTTP server written on the JDK's built-in `com.sun.net.httpserver` (no dependency), in the `chaos` module and packaged as its own container image. It verifies signatures, records every request (event ID, time, attempt), deduplicates on event ID, and can be told to fail, hang or rate-limit per endpoint path. The chaos invariant checker and load tests read its records.

### D14. Retention: a scheduled clean-up (F-23)

**Problem.** History tables only grow. We need to delete old terminal data on a schedule, and a schedule in a system with several worker processes raises a question that a single-server cron job doesn't: *who* runs it, and what stops every worker from running it at once?

**Recommendation: a cron-style trigger that starts an engine workflow, made exactly-once per period by an idempotency key.**

1. Every worker has a lightweight timer (Spring's built-in scheduling, no new dependency) that fires every `retention.interval`, say hourly.
2. On each tick, the worker asks the database for the current period (`date_trunc('hour', now())`, using the database clock) and starts the workflow `system.retention` with idempotency key `retention:<period>`.
3. The unique idempotency key means only the first worker's start creates a workflow. The others' starts return the existing one, so exactly one clean-up runs per period however many workers tick.
4. The clean-up then runs as an ordinary workflow, getting leases, retries, crash recovery and history for free. It deletes in batches of a few thousand rows, each batch in its own short transaction, and heartbeats between batches.
5. Deleting is idempotent (running it twice deletes nothing extra), so a crash mid-run is harmless: the retried step continues from what is left.

Each module cleans its own tables. The engine deletes terminal workflows, steps and attempts older than `retention.completed`, and dead-lettered ones after `retention.dead_lettered`. The webhook service registers its own clean-up the same way, for events, deliveries and attempts. This is why `delivery.workflow_id` is not a foreign key (section 4). The ability to start a workflow on a recurring schedule becomes a small, generic engine feature that knows nothing about what the workflow does.

**Consequences.** An idempotency key is remembered only as long as its event is kept, and replay works only inside the retention window. Both are documented in the API. Deletes create dead rows for autovacuum, the same concern as the `task` table, and are measured, not assumed.

**Options considered.**
- Spring `@Scheduled` on every worker with no coordination: every worker runs the clean-up at once. It's harmless because deletes are idempotent, but it's wasteful and leaves no record.
- `@Scheduled` plus a PostgreSQL advisory lock so that only one worker runs it: works, but a crash mid-run waits for the next tick, and there's no history.
- The ShedLock library: does the same coordination, as an extra dependency.
- OS cron or the `pg_cron` extension: outside the application and not in the stock image.
- Time-partitioned tables, dropping whole old partitions: much cheaper deletes at large scale, but partition management and composite keys add complexity. This is the next step if measured delete cost becomes a problem.

> **Built in Phase 3 (2026-11-26), M6 slice 1 ([ADR 0027](adr/0027-retention-one-batch-per-step-run-with-shared-windows.md)).** Differences from the text above:
>
> - **Periods and ticks.** Periods are buckets of `retention.interval` counted from the Unix epoch by the database clock, not `date_trunc('hour')`, so any interval works. Each worker ticks every `min(interval, 1 minute)` with a JDK scheduler, like its heartbeat and gauge threads; the engine libraries don't use Spring Boot.
> - **One batch per step execution.** Each step execution deletes one batch and returns `Defer(now)` while batches come back full. The engine's claim loop is the batch loop, so no step comes near its timeout and heartbeats aren't needed.
> - **Shared windows.** The engine (`engine.retention`) and the webhook service (`webhook.retention`) each have their own workflow, with the same `retention.*` windows, because requeueing a delivery needs its engine run.
> - **Locking against requeue.** The webhook clean-up locks candidate events, then their deliveries, and re-checks the deliveries before deleting, so a delivery requeued meanwhile is kept. Requeue answers 409 if retention removed the delivery or its run first.
> - **Expired signing secrets** are deleted too (ADR 0025's follow-up).
> - **Indexes.** `engine.workflow_run (status, updated_at)` and `webhook.event (created_at)` keep each batch from scanning its table.
> - **Fixed 2026-11-29 (M7 slice 1): "now" is the database's.** As first built, both clean-ups returned `Defer(Instant.now())`, a time from the worker's clock, against the rule in section 2. With the worker's clock ahead of the database's, each next batch waited that long. `RetentionIT` showed it when the Docker VM's clock fell 30 to 70 ms behind the Mac's. Both now return `StepResult.deferNow()`, a Defer with no time, which the engine records as the database's `now()`. That is the path graceful shutdown already used to give a task back.

## 7. More flows

### Crash recovery (S-1)

```mermaid
sequenceDiagram
    participant W1 as Worker 1
    participant DB as PostgreSQL
    participant W2 as Worker 2
    W1->>DB: claim task 42 (token 7, run_at = now + 30s)
    Note over W1: killed with SIGKILL mid-step
    Note over DB: 30 s pass, task 42 is due again
    W2->>DB: claim task 42 (token 8, attempt + 1)
    W2->>DB: fenced complete (token 8), commit
```

### Stalled worker is fenced (S-2)

```mermaid
sequenceDiagram
    participant W1 as Worker 1
    participant DB as PostgreSQL
    participant W2 as Worker 2
    W1->>DB: claim task 42 (token 7)
    Note over W1: frozen (docker pause), heartbeats stop
    W2->>DB: lease expired, claim task 42 (token 8)
    W2->>DB: fenced complete with token 8, succeeds
    Note over W1: resumes
    W1->>DB: fenced complete with token 7
    DB-->>W1: 0 rows, rolled back, result discarded
```

If worker 1 had already sent the HTTP request, the receiver gets the event twice with the same `webhook-id`. That is allowed (S-8), and the chaos suite counts it.

### Circuit opens (S-5)

```mermaid
sequenceDiagram
    participant W as Workers
    participant DB as PostgreSQL
    participant E as Failing endpoint
    W->>E: deliveries time out (attempts 1..N)
    W->>DB: completion hook sets circuit OPEN until T after N failures
    W->>DB: other deliveries to E: Defer to T + jitter (attempts not counted)
    Note over W,E: deliveries to healthy endpoints carry on
    W->>DB: at T one worker wins the probe (conditional UPDATE)
    W->>E: probe
    E-->>W: 200
    W->>DB: completion hook sets circuit CLOSED, deferred deliveries proceed
```

## 8. Failure modes

| Scenario | Mechanism | Verified by |
|---|---|---|
| S-1 worker crash | Lease in `run_at` expires, task due again | Chaos: `docker kill` a worker mid-run |
| S-2 stalled worker | Fencing token on every write | Chaos: `docker pause` past the lease, then unpause |
| S-3 claim race | `FOR UPDATE SKIP LOCKED` | Integration test: many concurrent claimers, assert no task claimed twice |
| S-4 endpoint errors | D3 backoff with jitter, then dead-letter | Integration test with test receiver failure modes |
| S-5 persistent failure | D10 shared circuit breaker + bulkhead | Chaos/integration: one endpoint failing, check healthy endpoints' latency |
| S-6 app restart | All state in PostgreSQL, graceful shutdown returns tasks | Chaos: restart all containers mid-run |
| S-7 DB unavailable | Workers back off and retry, API returns 503, fencing on recovery | Chaos: stop or kill PostgreSQL mid-run |
| S-8 lost acknowledgement | At-least-once, stable `webhook-id` | Chaos: invariant checker counts duplicates at the receiver |
| S-9 tenant burst | Oldest-first (no starvation). F-14 round-robin if built | k6 noisy-tenant scenario (F-13-ii) |
| S-10 client retry | Unique idempotency keys | Integration test |
| S-11 poison step | Attempts count every claim, so it dead-letters | Integration test: always-crashing handler |
| S-12 all workers down | Tasks and timers wait in the table | Chaos: stop all workers for minutes, then restart |
| S-13 tenant over its rate limit | D15 token bucket per tenant | Integration test plus a k6 scenario: one tenant over its limit gets 429s while another tenant's requests succeed |

After every chaos scenario, the invariant checker in the `chaos` module checks the invariants in requirements section 4 against the database and the receiver's records. It prints PASS or FAIL per invariant and the duplicate count.

**Chaos mechanics.** Tests start PostgreSQL, worker containers built from the app image, and the test receiver on one Docker network using Testcontainers. Faults are injected through Docker: kill (SIGKILL), pause (freezes the process), and stop or start PostgreSQL. Workers reach PostgreSQL by network alias, so a restart doesn't change the address they use. The exact Testcontainers calls for kill and pause will be confirmed against its documentation in Phase 2. **Rejected:** shell scripts around `docker compose`, because checking invariants in bash is fragile, and JUnit gives readable PASS/FAIL reports.

> **Settled in Phase 3 (2026-11-23), the ADR 0019 spike.** A throwaway program against Testcontainers 2.0.5, outside the build, tried each fault through the Docker client that Testcontainers hands out (`DockerClientFactory.instance().client()`, docker-java 3.7.1, already on the test classpath).
> - **Every fault works through that client, so the `docker` CLI isn't needed for them.** Pause froze the test receiver (requests timed out) and unpause brought it back. SIGKILL left exit code 137, and the container started again. PostgreSQL stopped in under 0.1 s, and accepted connections again about 250 ms after a start, after both a clean stop and a SIGKILL.
> - **Network aliases survive a restart.** That's why workers address PostgreSQL by alias.
> - **The host port does not survive a restart.** Docker gives the container a new one, while Testcontainers' `getMappedPort` still returns the old one. The harness therefore reads the port from `inspect` after a restart, for its own JDBC and HTTP calls from the host.
> - **The application image is built with the `docker` CLI (BuildKit), as Compose does.** Testcontainers' `ImageFromDockerfile` couldn't build `deploy/Dockerfile`: its client was still blocked sending the build context after 37 minutes, and no image was produced. The Dockerfile also needs BuildKit for its Maven cache mount.

> **Built in Phase 3 (2026-11-23), M5 slice 1.** The harness lives in `chaos/src/test` and runs with `-Pchaos`. Each scenario starts its own PostgreSQL, test receiver, API container and named worker containers (`worker-1`, ...), so the engine's worker ids show which worker owned each attempt. Leases are 5 s and retries start at 200 ms in these runs, so a scenario takes about a minute. The checker waits until no task is queued and no workflow or delivery is open, then checks the invariants as follows:
> - **INV-1:** every event the API accepted (202) is stored with one delivery per subscribed endpoint. No workflow or delivery is left open, and no task is left queued.
> - **INV-2:** no step has two completed attempts, and every completed step has exactly one. No delivery has two 2xx attempts. Every delivery's status agrees with its workflow's. No attempt's result was recorded after a newer claim of the same step had started (added in slice 2, below). A late write that got past the fence would break one of these.
> - **INV-3:** the receiver never got more requests for a delivery than the delivery log has attempt rows, and every DELIVERED delivery was accepted by the receiver at least once.
> - **INV-4:** duplicates are counted from the receiver's records and reported; they never fail a run.
> - **INV-5:** not applicable, because the delivery workflow has no compensation. Since M8 the engine's own tests check it: `SagaIT` runs 60 sagas with 8 concurrent claimers and requires that each one undoes exactly its completed steps that have a compensation, newest first (D5).
> - **SIG** (not in the requirements): every request the receiver got had a valid signature.
>
> The checker is tested too: after a healthy run, `InvariantCheckerChaosIT` breaks the database one way at a time and expects the matching invariant to fail.

> **Built in Phase 3 (2026-11-23), M5 slice 2.** S-2 and S-8.
> - **S-2 (`StalledWorkerChaosIT`).** Worker-1 is frozen with `docker pause` for 8 s, past its 5 s lease, after its requests have gone out. The receiver takes 10 s to answer, so worker-2's takeover claims are still in flight when worker-1 wakes: both workers hold the same tasks, and the task rows still exist. The test requires that worker-2 claimed some of the frozen tasks, that none of worker-1's results for them was recorded, and that worker-1 completes new work afterwards.
> - **What the runs showed.** Two writes check the token, at two moments. On waking, worker-1's overdue heartbeat usually runs first; its fenced `UPDATE` matches nothing, so the worker stops those steps before they produce a result. The recording transaction's fenced `DELETE` is what stops a result already in hand, as when a worker freezes between finishing a step and recording it. A pause can't be aimed into that gap, so `WorkflowEngineIT` tests it deterministically. In the chaos run, removing the heartbeat's token check alone left S-2 passing, with every late result rejected by the `DELETE`. Removing both made S-2 fail.
> - **Why INV-2 gained an ordering check.** With both token checks removed, the late writes landed *before* the new owner's results. So the step had only one COMPLETED attempt and one 2xx, the statuses agreed, and every earlier INV-2 check passed. The ordering check uses the fact that every recorded result passed the token check, and every claim moves the token. So for two attempts of one step, the older one's `finished_at` must come before the newer one's `started_at`. Both times come from PostgreSQL's clock. This check alone caught the 4 late writes.
> - **S-8 (`LostAcknowledgementChaosIT`).** The receiver takes 2 s and the HTTP timeout is 1 s, so every request sent while it is slow is applied by the receiver after the sender has recorded a timeout. Once the receiver answers promptly, the retries succeed. The test requires exactly one duplicate at the receiver per timed-out attempt, for the same delivery, and every delivery DELIVERED in the end. When the sender was changed to mint a new `webhook-id` per attempt, the receiver counted no duplicates at all, and INV-3 failed: the repeats were still there, but nobody could see them. S-1 covers the other way to lose an acknowledgement, a worker killed mid-request.

> **Built in Phase 3 (2026-11-23), M5 slice 3.** S-5, S-6, S-7 and S-12. Each was also run with the mechanism it tests broken on purpose, and failed each time. The numbers below come from single runs on the development laptop; they show the mechanisms at work and are not performance results.
> - **S-5 (`PersistentFailureChaosIT`).** One endpoint hangs while four stay healthy; each worker has 8 slots and the bulkhead allows 2 per endpoint. The bulkhead is checked from the delivery log: every request has a start time from the database and a duration timed from after that row is written, so counting how many of one worker's requests overlap can't exceed the true number. The test requires that this count never exceeds the bulkhead, that the circuit opened and deferred deliveries, that no healthy delivery needed a second attempt or waited as long as one request timeout (2 s), and that everything is delivered once the endpoint recovers. Disabling the bulkhead let one worker have 8 requests open to the hanging endpoint; disabling the circuit sent 46 requests to it instead of 11, from 160 deliveries. Each alone kept the healthy deliveries' waits under 510 ms, because the other mechanism, or the other worker's free slots, made up for it. With both disabled, the healthy deliveries' p95 wait rose from about 0.2 s to about 11 s. The run also shows the cost noted under D10: each delivery held by the open circuit was claimed and deferred about seven times.
> - **S-6 (`RestartAllChaosIT`).** The API and both workers get SIGTERM together, then PostgreSQL is stopped, and all are started again in reverse order, as Compose does. The receiver stays up, because it stands for the outside world. It answers after 8 s and the shutdown grace is 2 s, so the steps in flight are still waiting when the grace ends, and the worker returns them uncounted. The test requires each application container to exit by itself (status 143, not Docker's SIGKILL), at least one task to be returned and none left for its lease, and no attempt row left without an outcome, unlike after a crash (S-1). With the return step removed from `Worker.stop()`, the test failed.
> - **S-7 (`DatabaseOutageChaosIT`).** PostgreSQL is stopped cleanly and, later, killed with SIGKILL, for 10 s each, twice the lease, while events keep arriving. The test requires the API to answer only 202 or 503 during each outage, the API and worker processes to keep running without a restart, and every invariant to hold afterwards. Each request waits up to the pool's 5 s connection timeout, so only a few requests are answered during each outage. Making the authentication filter answer 500, or letting a failed claim escape the worker's poll loop, made the test fail. Testcontainers starts PostgreSQL with `fsync=off`. That doesn't weaken this test: a killed process leaves the operating system's file cache intact, and committed WAL is already there. Nothing here tests a power cut.
> - **S-12 (`AllWorkersDownChaosIT`).** Every endpoint fails at first, so each delivery has a retry scheduled; then both workers are killed for a minute. The API accepts 20 more events meanwhile, and the endpoints recover. The test requires that no attempt started while the workers were down, that some retries and leases came due during that time, that every delivery was still queued at the restart, and that all were delivered afterwards. Making the claim query skip tasks more than 20 s overdue left all 80 queued, and INV-1 failed. The circuit breaker is effectively disabled in this scenario, because it would hold the failing deliveries back, which is S-5's subject.
> - **A harness flake seen once.** In one S-6 run, the harness couldn't reach PostgreSQL from the host after its restart, although its log said it was ready. The connection was accepted and then closed before PostgreSQL answered. Colima's log showed the new port's forward being set up in the same second as three others were being removed. Thirty stop-and-start cycles of a throwaway container, ten of them under the same conditions, didn't reproduce it, and the next S-6 runs passed. If it recurs during the repeated runs of slice 4, it needs a fix, such as a relay container whose host port never changes, and an ADR.

> **Built in Phase 3 (2026-11-24), M5 slice 4: three consecutive runs.** `chaos/run-suite.sh` ran the whole suite three times in a row, each a clean build from the same working tree, on the development laptop (Apple M4, 16 GB; Docker VM with 4 CPUs and 7.7 GiB). All three passed, every scenario in each, in 301 s, 296 s and 302 s. The summary is kept in `chaos/results/20261123T202324Z/summary.md`. Duplicate counts per run: S-1 48, 48, 48; S-2 4, 4, 4; S-5 11, 11, 11; S-6 32, 42, 37; S-7 38, 33, 26; S-8 32, 32, 32; S-12 0, 0, 0. They vary where timing decides them: how many steps are in flight when SIGTERM arrives (S-6), and how many results are waiting to be recorded when PostgreSQL goes (S-7). The Colima port-forwarding flake from slice 3 did not recur, so no fix or ADR for it was needed. The earlier full run that took 532 s was slower in every scenario, not in one step; solo runs of the same scenarios during slice 3 took about as long as these. Its container logs no longer exist, so the cause is not known.

## 9. Observability

Metrics are recorded with Micrometer and exposed through Spring Boot Actuator. Proposed names:

| Metric | Type | Why |
|---|---|---|
| `steadyflow.tasks.claimed`, `.completed`, `.retried`, `.deferred`, `.dead_lettered` | counters | Throughput and failure rates |
| `steadyflow.tasks.lease_lost` | counter | Crash recoveries and fenced stale writes |
| `steadyflow.queue.oldest_due_age` | gauge | Backlog lag. The best single signal that workers are falling behind |
| `steadyflow.dlq.size` | gauge | Work needing a human |
| `steadyflow.timer.lateness` | timer | Delayed-step precision (F-11) |
| `steadyflow.delivery.duration` (tag: outcome) | timer | HTTP latency by result |
| `steadyflow.circuit.transitions` (tags: from, to) | counter | Breaker behaviour |
| `steadyflow.ratelimit.rejected` (tag: limit) | counter | How often, and on which limit, requests are limited |
| `steadyflow.retention.deleted` (tag: table) | counter | Clean-up is running and keeping up |

Gauges that need a query (oldest due age, DLQ size) are refreshed by one periodic query rather than computed on each scrape. Logs record each state transition with workflow, step, tenant and delivery IDs, and never secrets or signing keys.

> **Built in Phase 3 (2026-11-24), M5 slice 4 ([ADR 0026](adr/0026-metrics-with-micrometer-on-a-separate-management-port.md)).** Every meter in the table exists except `steadyflow.retention.deleted`, which comes with retention in M6 (built 2026-11-26, tagged with the table). What changed from the proposal:
>
> - **Two meters where the table has `lease_lost`.** `steadyflow.tasks.lease_expired` is counted by the worker whose claim takes over a task whose earlier lease ran out, which is a crash or stall recovery. `steadyflow.tasks.lease_lost` (tag `stage`: `start`, `running`, `record`, `return`) is counted by the worker that finds its own lease gone. A stale write rejected by the fence is `stage=record`.
> - **Lateness covers every claim.** `steadyflow.timer.lateness` is how long a task had been due when it was claimed, by the database clock. The claim statement returns it from the row's `run_at` before the update. Every task is a timer (D4), so this covers new tasks, retries, deferrals and expired leases. Delayed steps (F-11, built in M7) are one more kind.
> - **Counted after commit.** Engine results are counted once their transaction has committed, and circuit transitions in an after-commit hook, so a rolled-back result is never counted. Delivery durations are recorded when the HTTP call ends, since the call happened either way.
> - **Gauges are refreshed by each worker,** every `worker.gauge-refresh` (default 15s), and show NaN after a failed refresh. Every worker reports the same system-wide value, so aggregate with max.
> - **Tags.** `delivery.duration` is tagged `outcome`: `success`, `http_error`, `timeout`, `network_error` or `interrupted`. `circuit.transitions` is tagged `from` and `to` with the state names. `ratelimit.rejected` is tagged `limit`: `ingest`, `management` or `auth_failure`. There are no tenant or endpoint tags.
> - **Served on the management port, 8081, as JSON** (`/actuator/metrics/{name}`), apart from the API port. No Prometheus registry yet.
>
> **Added in Phase 3 (2026-12-02), M8 ([ADR 0031](adr/0031-fair-claim-split-between-partitions-with-due-work-then-oldest-first.md)).** `steadyflow.claim.size`, a distribution summary tagged `pass` (`fair` or `fill`), records how many tasks each claim statement took, zero included, so its count is the number of claim statements. The load runs sample it per worker into `claims.csv`.

> **Added in Phase 3 (2026-12-03), M8 ([ADR 0032](adr/0032-saga-compensations-declared-recorded-and-resumed.md)).** `steadyflow.tasks.compensating` counts steps that failed permanently and started their run's compensation, and `steadyflow.tasks.compensated` counts compensations that completed. A compensation's retry counts as `retried`, and its permanent failure as `dead_lettered`.

**Load-test latency is measured from the database, not the receiver.** "Ingest to first attempt" is `delivery_attempt.started_at − event.created_at`. Both are set by the database clock, so clock differences between the Mac host and the Docker VM can't skew it. A script in `loadtest` runs the queries after each run and writes the results next to the k6 output.

## 10. Configuration

Every limit and duration is a setting with a default (CLAUDE.md). Defaults are chosen in Phase 3 and tuned from measurements, not asserted here.

| Setting | Controls |
|---|---|
| `lease_duration`, `heartbeat_interval` | Crash-recovery time versus false lease expiry |
| `poll_interval_min`, `poll_interval_max` | Pickup latency and timer precision versus idle database load |
| `max_in_flight` | Per-worker concurrency |
| `retry.base`, `retry.cap`, `retry.max_attempts` | Default retry policy (overridable per step) |
| `http.connect_timeout`, `http.request_timeout`, `http.max_response_bytes` | Outbound delivery |
| `circuit.failure_threshold`, `circuit.open_base`, `circuit.open_cap` | Breaker behaviour |
| `bulkhead.per_endpoint` | In-flight cap per endpoint per worker |
| `delivery.max_age` | How long a delivery may be held back by a circuit or bulkhead before it is dead-lettered (ADR 0024) |
| `ingest.max_payload_bytes` | 256 KB per requirements |
| `outbound.allowlist` | Addresses exempt from the SSRF policy (dev and test only) |
| `step.execution_timeout` | Default per-step time limit (overridable per step) |
| `retention.interval`, `retention.completed`, `retention.dead_lettered`, `retention.batch_size` | Clean-up schedule, windows and batch size |
| `ratelimit.ingest_rate/_burst`, `ratelimit.management_rate/_burst`, `ratelimit.auth_failure_rate/_burst`, `ratelimit.auth_failure_max_addresses` | Default bucket rate and burst for each limit (tenants can have overrides), and how many client addresses the failed-authentication throttle remembers |
| `operator.key_hash` | SHA-256 of the operator key (F-22) |
| `shutdown.grace_period`, `db.pool_size` | Shutdown and connection pool |

## 11. Testing approach

The detailed per-milestone test plan comes in Phase 2 (`docs/plan.md`). The layers:

- **Unit tests**: pure logic with no I/O: backoff calculation, response classification, signature generation, circuit state transitions, SSRF address checks.
- **Integration tests** (JUnit 6 + Testcontainers PostgreSQL): claim races, fencing, retries, dead-letter and requeue, delayed steps, sagas, idempotent ingest, tenant isolation (tenant A can't see tenant B), delivery against the test receiver.
- **Chaos tests**: section 8.
- **Load tests**: k6 baseline (F-13-i) first, advanced scenarios (F-13-ii) later, run as described in requirements Q-11. The advanced scenarios include a run with about 1,000 mostly idle tenants, which measures whether the claim path slows down as the number of tenants grows.

> **Built in Phase 3 (2026-11-27), M6 slice 2: the baseline.** `loadtest/run.sh` starts its own copy of the Compose stack, as the Compose project `steadyflow-load`, for each run. Each run has a fresh database and generated credentials. The script then:
> 1. runs k6 at a constant arrival rate;
> 2. waits for every delivery to finish;
> 3. measures delivery latency in SQL from PostgreSQL's own timestamps, so no two clocks are compared;
> 4. records the machine, the configuration and the commit.
>
> The fixed resource budget of Q-11 is the Docker VM (4 CPUs, 7.7 GiB), which every container shares; containers have no limits of their own. The three runs and what they show are in the README under "Measured results".
>
> Run 2 is kept, not rerun. For about 12 s the database served no client, and the run missed the ingest target. Dropping it would have reported only the good runs. Making the runs, I also found the test receiver was the hidden bottleneck: its `CopyOnWriteArrayList` copied the whole record list on every request, which is quadratic over a run. It now uses a `ConcurrentLinkedQueue`.

> **Built in Phase 3 (2026-12-01), M7: the advanced scenarios.** `loadtest/scenarios.js` runs `noisy-tenant`, `slow-endpoint` and `many-tenants` through the same `run.sh`. Each run's control, test and after phases are compared within the run, not against the baseline, so drift between runs doesn't enter the ratio. A phase is recorded in the event type (`load.<phase>`), and an endpoint's group in its name, so `loadtest/scenarios.sql` can group latencies by both from database timestamps alone. The slow endpoint is the test receiver switched to hanging mid-run. The scenario's parameters came from short pilot runs, which are not reported. A 2-minute 25× burst was run and not reported, because it overloaded the harness: k6's connections through Colima's port forwarding were reset. The scenarios found the circuit breaker's herd (ADR 0030).

## 12. Technology choices and proposed dependencies

### D12. Database access and migrations

**Recommendation: plain SQL through Spring's JDBC support, with Flyway for migrations.** The core of this system is a handful of precise SQL statements (`SKIP LOCKED` claims, fenced deletes, `ON CONFLICT` inserts). Writing them directly makes them visible, reviewable and easy to explain. Spring JDBC also lets the engine join the caller's transaction, which ingest needs (section 6.2). Flyway applies versioned SQL migration files in order at startup, and each module ships its own migrations.

**Rejected:**
- JPA/Hibernate: it hides the SQL that matters most, and dirty checking and caching make "exactly which statement ran" harder to reason about.
- jOOQ: type-safe, but adds a dependency and code generation for about a dozen queries.
- Liquibase: equivalent to Flyway, but plain SQL files are simpler to read.

### D13. Concurrency and HTTP client

**Recommendation: Java 21 virtual threads for step execution, and the JDK's `java.net.http.HttpClient` for delivery.** Each delivery mostly waits on the network. Virtual threads make waiting cheap without callback-style async code, and the JDK client supports connect and request timeouts with no extra dependency.

One caution to verify in Phase 2: on Java 21, a virtual thread that blocks inside a `synchronized` block holds on to its OS carrier thread ("pinning"). JDK 24 removed this (JEP 491), but we are on 21. JDBC and HTTP calls don't happen inside our own `synchronized` blocks, but we need to check whether the PostgreSQL JDBC driver version we choose still uses `synchronized` internally.

**Rejected:**
- A fixed platform-thread pool: works, but each waiting delivery costs a full OS thread, so concurrency is capped low.
- Reactive WebClient/WebFlux: a different programming model and a heavier stack for no gain here.
- Apache or OkHttp clients: more dependencies for features we don't need.

### Proposed dependencies

Proposed here, not added. Each is approved in Phase 2, with versions checked against official documentation then. Spring Boot 4.x is now the target (requirements section 6). Its official 4.0 migration guide renames and splits several starters, and the names below follow it.

| Dependency | Why | Notes |
|---|---|---|
| `spring-boot-starter-webmvc` (Tomcat 11, Jackson 3) | REST API, JSON | Replaces `spring-boot-starter-web`, now deprecated. Jackson 3 uses `tools.jackson` packages, so Jackson 2 examples don't apply directly |
| `spring-boot-starter-jdbc` (HikariCP) | SQL access and connection pool | D12 |
| PostgreSQL JDBC driver | Database driver | Check pinning behaviour (D13) |
| `spring-boot-starter-flyway` | Versioned migrations | D12. Boot 4 needs this starter to auto-configure Flyway; Flyway's PostgreSQL module also needs checking |
| `spring-boot-starter-actuator` | Health and metrics endpoints | Exposes Micrometer (fixed stack) |
| Spring Boot test starter, Testcontainers 2.x (PostgreSQL) | Tests | Boot 4 manages Testcontainers 2.0. Boot 4.1.2 manages JUnit 6.0.3, adopted with the owner's agreement (ADR 0002) |

**Not used:** JPA, Spring Security, Resilience4j, Redis, any message broker, any third-party HTTP client. Optional later and separately approved: a Prometheus registry plus Prometheus and Grafana containers for viewing metrics, and Awaitility for async test assertions (hand-written polling helpers work too).

## 13. Decisions summary

| # | Decision | Recommendation | Status |
|---|---|---|---|
| D1 | Deployment topology (Q-9) | One app, API and worker roles, separate containers | Approved |
| D2 | Claiming work | `SKIP LOCKED` + lease in `run_at` + heartbeat + fencing token | Approved |
| D3 | Retry and backoff | Capped exponential, full jitter, per-step policy | Approved |
| D4 | Delayed steps | Future `run_at` in the same task table | Approved |
| D5 | Sagas | Orchestrated, sequential, reverse order | Approved |
| D6 | Authentication and provisioning | Hashed multi-key API keys, operator API, servlet filter | Approved |
| D7 | Idempotency and outbox | Unique keys per layer. The task table is the outbox | Approved |
| D8 | Signing and replay protection | Standard Webhooks headers, HMAC-SHA256, 5-minute window | Approved |
| D9 | Signing secret storage | Plaintext with `secret_format` column, AES-GCM later | Approved |
| D10 | Circuit breaker | Shared PostgreSQL state + per-worker bulkhead | Approved |
| D11 | Tenant fairness | Oldest-first for the Must, LATERAL round-robin if F-14 is built | Approved |
| D12 | Database access, migrations | Plain SQL via Spring JDBC, Flyway | Approved |
| D13 | Concurrency, HTTP client | Virtual threads, JDK HttpClient | Approved |
| D14 | Retention | Per-period trigger starts an engine workflow, idempotent per period, batched deletes | Approved |
| D15 | Rate limiting | Token bucket. Tenant limits in PostgreSQL, failed-auth limit in memory | Approved |

## 14. Open questions

None. Answered on 2026-11-12: Spring Boot moves to 4.x; rate limiting is in scope, with tenant limits in PostgreSQL (D15); signing secrets are plaintext for now (D9); load tests use 2 endpoints per event; tenants are provisioned by an operator API, with self-service signup as a Could (D6); a 1,000-tenant measurement is added to the advanced load scenarios. Items marked "to verify" in this document are checked in Phase 2, and the results are recorded in the ADRs.

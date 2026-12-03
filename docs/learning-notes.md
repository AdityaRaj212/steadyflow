# Learning notes

Concepts I picked up while building steadyflow, one section per milestone, in my own words.

## M0. Build skeleton and local stack

**Maven multi-module and the parent POM.** The root `pom.xml` lists the six modules and inherits from `spring-boot-starter-parent`. The parent pins compatible versions of everything Spring Boot manages (JUnit, Flyway, the PostgreSQL driver, Testcontainers), so module POMs name a dependency without a version. If I override one of those versions I am leaving the combination Spring tested. Only `webhook-service` uses the Spring Boot Maven plugin, because it is the only runnable app; `engine-core` and `engine-worker` are plain library jars. Module boundaries enforce the dependency direction for free: `engine-core` cannot import webhook classes because webhook code is not on its classpath.

**Maven Wrapper.** `./mvnw` downloads a pinned Maven version (3.9.16) on first use, so everyone builds with the same Maven. I added `distributionSha256Sum`, so the wrapper refuses a download that doesn't match the checksum I verified against Apache's published SHA-512. This caught a real problem: the build container had no `unzip`, so the wrapper quietly downloaded the `.tar.gz` instead of the `.zip`, and the checksum didn't match. The fix was installing `unzip` in the build stage, not turning the check off.

**One image, several roles.** The same jar runs as `api`, `worker` or both, chosen by `steadyflow.roles` (env var `STEADYFLOW_ROLES`). The roles are bound into a Java record with `@ConfigurationProperties`. Its constructor throws if the list is empty or missing, and Spring rejects unknown role names, so a misconfigured container fails at startup instead of running with the wrong behaviour. That's "fail fast": find config mistakes at deploy time, not hours later.

**Spring property precedence.** Command-line arguments beat `application.yaml`, which beats "default properties". My first integration test passed the test database's username through `SpringApplicationBuilder.properties(...)`. Those are default properties, so `application.yaml`'s `username: steadyflow` won and the connection failed. Passing them as `--key=value` arguments fixed it.

**Two Flyway instances, one per schema.** Each module owns a PostgreSQL schema (`engine`, `webhook`) with its own `flyway_schema_history` table, so the two modules' migration version numbers can never collide. Spring Boot's own Flyway setup switches itself off as soon as I define any `Flyway` bean (`@ConditionalOnMissingBean`), so I define both, plus two `FlywayMigrationInitializer` beans, with `@DependsOn` making the engine go first. Spring Boot treats any `FlywayMigrationInitializer` as a "database initializer" and creates database-using beans only after it, so code never sees a half-migrated schema. This broke an assumption in ADR 0014, so it got its own ADR (0020) instead of a silent change.

**Concurrent migrations are safe.** All three containers start together and all run Flyway. On PostgreSQL, Flyway takes an advisory lock (`pg_try_advisory_lock`), so one container applies the migrations and the others wait, then see "up to date". I saw exactly this in the Compose logs.

**Testing the migration order.** The history table's `installed_on` defaults to `now()`, which in PostgreSQL is the start time of the transaction. The engine migration commits before the webhook migration starts, so the engine's timestamp must be strictly earlier. The test checks that against a real database instead of trusting the annotation.

**Testcontainers.** Integration tests start a real `postgres:18.7` container, the same image Compose uses, so I test against what I run. The container is started once per test class, and each test boots the real app against it. On colima, Testcontainers needs `docker.host` in `~/.testcontainers.properties` (it doesn't read Docker contexts). Its clean-up container, Ryuk, also needs `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock`, because it mounts the socket path as seen inside the VM.

**Unit tests vs integration tests.** Files named `*Test` are fast unit tests run by Surefire in the `test` phase. Files named `*IT` need Docker and run with Failsafe in the `verify` phase. Failsafe runs after packaging and still lets clean-up run when tests fail.

**Docker image choices.**
- *Multi-stage build:* the JDK and Maven stay in the build stage, and only a JRE plus the jar ship.
- *BuildKit cache mount:* `--mount=type=cache` keeps `~/.m2` between builds, so dependencies download once. It needs BuildKit, which on Homebrew's Docker CLI means the `docker-buildx` plugin.
- *Non-root user* (`uid 10001`): if the app is compromised, the attacker isn't root in the container.
- *Exec-form `ENTRYPOINT`:* java runs as PID 1 and receives `SIGTERM` directly. That matters later for graceful shutdown (S-6).
- *`-XX:MaxRAMPercentage=75`:* the JVM sizes its heap from the container's memory limit, not the host's.

**Compose details.**
- *Health checks:* `postgres` uses `pg_isready`, the apps use `/actuator/health`. The apps wait for `postgres` to be healthy (`depends_on: condition: service_healthy`), not just started.
- *Health depends on the database:* `/actuator/health` includes a database check, so "UP" means the app can actually reach PostgreSQL.
- *Loopback-only ports:* ports are published on `127.0.0.1`, so nothing is reachable from the network.
- *No committed secrets:* the database password comes from an ignored `.env` file, and Compose refuses to start without it (`${POSTGRES_PASSWORD:?...}`).
- *PostgreSQL 18 volume path:* the image keeps its data in `/var/lib/postgresql/18/docker`, so the volume mounts `/var/lib/postgresql`, not the old `/var/lib/postgresql/data`.

## M1. Engine happy path

**The queue is a table, and "due" is a timestamp.** A `task` row exists only while a step is pending or running, so the hot table is as small as the backlog. There's no `status` column on it: a task is *due* when `run_at <= now()` and *leased* when `run_at` is in the future. One indexed comparison does the work of a state machine, and a crashed worker's task comes back on its own when the lease time passes. Nobody has to notice the crash.

**`FOR UPDATE SKIP LOCKED` protects the claim itself.** Two workers running the claim at the same instant both still see task 42 as due, because neither has committed. `FOR UPDATE` locks the rows one of them picked; `SKIP LOCKED` makes the other skip those rows instead of waiting. The lock lasts only for the claim transaction. After commit, the moved `run_at` is what hides the task. The claim is a single `UPDATE ... FROM (SELECT ... FOR UPDATE SKIP LOCKED)` statement, so select-and-update can't be split by a crash. My test fires eight claimers at 500 tasks and checks every id is claimed exactly once.

**Fencing token.** Each claim increments `lease_token`. Every later write about that task says `WHERE lease_token = :mine`. If a worker stalls (GC pause, network blip), its lease expires, another worker claims the task and the token moves on. When the stalled worker wakes up and tries to record its result, its `DELETE ... WHERE lease_token = old` matches zero rows. I throw `LeaseLostException` inside the transaction, so *everything* in it rolls back, including the completion hook's writes. The test proves the hook's row never appears. The token is a number, not a timestamp: it's immune to clock skew and to two workers holding "the same" lease in different seconds.

**Two short transactions around the handler, never one across it.** T2 records that the attempt started (and is fenced too: a stale worker never even inserts an attempt row). Then the handler runs with no connection held. Then T3 records the result. If the worker dies between T2 and T3, the attempt row stays with `outcome = null`: the honest record that something ran and we don't know how it ended (S-8). This is why the pool can stay small while hundreds of steps wait on HTTP calls.

**Every claim is an attempt.** `attempt` is incremented in the claim, not when the handler finishes. So a step that crashes its worker every time still hits `max_attempts` and gets dead-lettered, instead of looping forever (S-11).

**Idempotent start, and why "the task table is the outbox".** `workflow_run` has `UNIQUE (workflow_type, idempotency_key)`, and start does `INSERT ... ON CONFLICT DO NOTHING`. Zero rows means "already exists", and the caller gets the existing id back. Start runs with `PROPAGATION_REQUIRED`, so if the caller already has a transaction open, the run and its first task commit together with the caller's own rows. The test opens a transaction, starts a workflow, throws, and checks the run and its task are both gone. In M2 ingest will write the event, deliveries and their first tasks in one commit, which is the outbox pattern without a separate outbox table.

**Completion hooks.** A handler can attach a callback that the engine runs inside T3 and tells what it decided (completed, retry scheduled, dead-lettered). Any database write the hook makes through the same DataSource joins that transaction (Spring binds the connection to the thread), so it commits if and only if the engine's result commits. The engine never learns what tables the hook touches. That's how the webhook service will keep `delivery.status` in step with engine state without a foreign key between the two schemas.

**Opaque JSON.** Input and outputs are `jsonb` columns, but the engine only ever moves them around as `String`. PostgreSQL validates them on insert (a test proves `not json` is rejected) and normalises the formatting, which is why tests compare against `{"a": 1}` with a space. Keeping Jackson out of `engine-core` keeps the library small and the engine ignorant of what it carries.

**Durations into SQL.** I pass durations as fractional seconds and let PostgreSQL build the interval: `now() + make_interval(secs => :leaseSeconds)`. All lease arithmetic uses the database clock, so workers never need agreeing clocks (requirement INV-6), and the driver's `PGInterval` type stays out of the engine's compile dependencies.

**Virtual threads with a semaphore.** The worker runs each step on a new virtual thread (`Executors.newThreadPerTaskExecutor` with `Thread.ofVirtual()`), and a `Semaphore(maxInFlight)` bounds them. The poll loop asks the claim for at most the number of free permits, so a worker never leases more than it can start. Idle back-off doubles the pause from `pollIntervalMin` to `pollIntervalMax` and resets the moment a claim returns work, which is the knob between pickup latency and idle database load.

**Library, not framework.** `engine-core` and `engine-worker` depend only on `spring-jdbc` and `spring-tx`. They know nothing about Spring Boot, `@ConfigurationProperties` or beans. The application binds `steadyflow.engine.*` and `steadyflow.worker.*` into plain records and constructs the engine objects itself in `EngineConfig` and `WorkerConfig`. A custom `@ConditionalOnRole(WORKER)` keeps the `Worker` out of API-only processes, and a `SmartLifecycle` starts it after the context is ready and stops it on shutdown.

**The host JDK is not the runtime image.** Every test passed, then both worker containers crash-looped in Compose: `RandomGenerator.getDefault()` wants the `L32X64MixRandom` algorithm from the `jdk.random` module, which the Temurin *JRE* image doesn't include, while the host *JDK* does. `ThreadLocalRandom` (in `java.base`) does the job. The lesson is the smoke run itself: integration tests prove the code, but only starting the real image proves the deployment. I'll keep `docker compose up` as part of every milestone's acceptance.

## M2. Webhook path end to end

**The body is bytes, not an object.** The ingest controller reads the raw request body instead of binding it to a Java object, and `event.payload` is `bytea`, not `jsonb`. The signature covers exact bytes, so if I parsed and re-serialised the JSON, key order or whitespace could change and the receiver's check would fail. I still parse the body once, to reject anything that isn't a single JSON document, and then throw the parsed tree away. The event type travels in an `Event-Type` header for the same reason: wrapping the body in an envelope would mean re-serialising it.

**A size cap that can't be bypassed.** `BoundedBody` rejects a `Content-Length` over 256 KB without reading anything, and otherwise reads at most 256 KB + 1 bytes. That one extra byte is how I tell "exactly at the limit" (accepted) from "over it" (413). A chunked request has no `Content-Length`, which is why the read itself has to be bounded and not just the header check.

**Idempotent ingest, in three outcomes.** `INSERT ... ON CONFLICT ON CONSTRAINT event_idempotent DO NOTHING` either inserts the event or reports that the key was already used. If it was used, I compare a SHA-256 over the event type and the exact body:
- equal hashes mean a genuine retry, so the caller gets the original event id;
- different hashes mean the key was reused for a different request, so the caller gets 409.

If two identical requests race, the second `INSERT` waits on the unique index until the first commits, then sees the conflict. So exactly one event exists, without any locking code of mine.

**Fan-out is the outbox.** In one `@Transactional` method, ingest inserts the event. Then, for each subscribed endpoint, it calls `engine.start(...)` (which joins the transaction) and inserts the delivery row. Event, deliveries, workflow runs and first tasks commit together or not at all, and only then does the client get 202. The engine stays ignorant of webhooks: it gets an opaque `partition_key` (the tenant id) and opaque JSON input (`{"delivery_id": ...}`).

**The delivery step, and where each write goes:**
1. Read the delivery, event and endpoint in one query, plus the current secrets. No transaction is needed for reads.
2. Insert the `delivery_attempt` row on its own, in autocommit mode, *before* the HTTP call. If the worker dies mid-call, the row remains with no outcome: the honest "it happened, result unknown".
3. Sign and POST with no connection held.
4. Return the result with a completion hook. The hook fills in the attempt's status, duration and response snippet and sets `delivery.status`, inside the engine's fenced transaction. A stale worker's hook rolls back with its result, so the delivery log can never claim something the engine didn't record.

**Standard Webhooks signing.** Signed content is `id.timestamp.body`, HMAC-SHA256, base64, prefixed `v1,`. The key is the base64-decoded part of `whsec_...`, not the text itself. Including the timestamp in the signed content stops an attacker changing it, so receivers can reject old captured requests. Including the id lets them deduplicate. I tested against the spec's reference vector, and recomputed that vector myself with `openssl` before trusting it.

**The receiver checks the signer, not the signer itself.** The test receiver in `chaos` has its own HMAC code and knows nothing about steadyflow's classes. If the tests verified signatures with the same code that made them, a wrong separator would pass everywhere. I checked this by breaking the signer on purpose: the reference-vector tests failed, and the end-to-end tests timed out because the receiver rejected every request.

**API keys: a fast hash is enough here.** A key is `sf_<key id>_<secret>`. The key id is public and indexed, and I store only the SHA-256 of the secret. Slow hashes like bcrypt exist to make guessing human passwords expensive, but a 32-byte random secret can't be guessed, so a fast hash loses nothing and keeps authentication cheap. Comparison uses `MessageDigest.isEqual` (constant time). The secret is checked *before* the key's state, so without the secret a caller can't learn whether a key is revoked or a tenant suspended.

**404, not 403, for another tenant's data.** Every query takes the tenant id from the authenticated key, never from the request. Another tenant's endpoint simply isn't found by `WHERE id = ? AND tenant_id = ?`, so the API can't even confirm that an id exists.

**Soft delete keeps history honest.** Deleting an endpoint sets `deleted_at`. The delivery log still refers to the endpoint, and an in-flight delivery to it fails cleanly ("endpoint deleted") instead of hitting a missing row.

**JDBC details worth remembering:**
- Named parameters expand a Java collection into an `IN (...)` list, so a PostgreSQL `text[]` needs a real SQL array (`connection.createArrayOf`).
- Optional filters such as `CAST(:status AS text) IS NULL OR status = :status` need the `CAST`, because PostgreSQL can't infer the type of a parameter that is null.
- PostgreSQL `text` can't hold a NUL character, so a receiver's response bytes are cleaned before they're stored.

**The HTTP client is deliberately boring.** One shared JDK `HttpClient`:
- a connect timeout, and a request timeout on every request (without one it waits forever);
- `Redirect.NEVER` stated explicitly: following a redirect would send the payload somewhere the tenant never registered, and would get past the SSRF checks coming in M4;
- HTTP/1.1, because with HTTP/2 the JDK client tries an upgrade on every cleartext request;
- only the first 1 KB of a response is read.

**Smoke test with Compose.** `deploy/e2e-smoke.sh` runs the acceptance story with curl and jq against the real containers. The operator key is never stored on the server: Compose passes only its SHA-256 in `STEADYFLOW_OPERATOR_KEY_HASH`. Every `docker compose` command, even `ps`, re-reads the Compose file and needs every variable it requires.

**Unique tenant names, and why `ON CONFLICT` beats catching the error (ADR 0021).** Testing in Postman showed the same tenant name could be created twice, which confuses the operator, and a retried create would leave an orphaned tenant whose key nobody has. Now a unique index on `lower(name)` makes names unique ignoring case, and the service strips surrounding spaces first. The insert says `ON CONFLICT ((lower(name))) DO NOTHING RETURNING ...`: no row back means the name is taken, and the service answers 409 before generating a key. I could have caught the unique-violation exception instead, but in PostgreSQL an error aborts the whole transaction, so nothing else could run in it. Two simultaneous creates with the same name are safe: the second insert waits on the index until the first commits, then does nothing.

## M3. Engine reliability

**What a heartbeat is for.** A lease must outlast the slowest step, or a healthy worker loses its task halfway through. But a long lease means a crashed worker's task sits idle for that long. Heartbeats break that link: the lease stays short (30 s), and a worker that is alive keeps extending it every lease/3. One statement covers every task the worker holds (`UPDATE ... FROM unnest(ids, tokens)`). Lease/3 means two heartbeats can be missed, say to a GC pause or a database blip, before the lease runs out.

**A heartbeat is also an early warning.** If the heartbeat's `UPDATE` doesn't return a task's id, the token moved: another worker owns that task now. The worker then stops the step at once, instead of finishing work the fence will reject anyway. Fencing still guarantees correctness; the early stop only saves effort and avoids a pointless duplicate HTTP call.

**Heartbeats prove the process is alive, not that the step is making progress.** That's why each step also has an execution timeout. The handler runs on its own virtual thread, and the step's thread waits for whichever comes first: the result, the timeout, or a stop signal. On a timeout or stop, the handler's thread is interrupted. Java can't kill a thread, so a handler that ignores interrupts keeps running. Nothing it returns is recorded, though, because the engine stopped listening.

**A timed-out handler still gets to report (ADR 0023).** My first version recorded its own bare `Retry` on timeout, with no hook. The M3 demo caught the cost: the delivery-log row stayed "unfinished", and when every attempt timed out the engine said DEAD_LETTERED while the delivery still said PENDING. Now the engine interrupts, then waits a short `interrupt-grace` (1 s) for the handler's own result and records that with its hook. The delivery step already answers an interrupt with a `Retry` that finishes its row, so the log and the engine agree again. If the handler ignores the interrupt, the engine falls back to the bare timeout, and on the last attempt it calls `onAttemptsExhaustedWithoutResult` so the caller can still mark its record dead-lettered. I rejected "make the HTTP timeout shorter than the step timeout" because it only covers the HTTP call, not a stall anywhere else in the handler.

**Stop signals never interrupt a database call.** I didn't want shutdown or lease loss to interrupt the thread that talks to PostgreSQL. On a virtual thread, interrupting blocking socket I/O closes the socket, which could kill a transaction halfway. So the worker completes a `CompletableFuture` in the task's `Lease`, and only the wait for the handler reacts to it. T2 and T3 always run to their end.

**Full jitter.** After attempt n fails, the delay is random between 0 and `min(cap, base × 2^(n-1))`. Exponential growth gives a struggling receiver room to recover. The randomness stops a thousand deliveries that failed together from all retrying in the same second. I double step by step up to the cap instead of shifting `1 << n`, so attempt 64 can't overflow. The random source is injected, so a seeded `Random` makes the test deterministic.

**Every write that ends my ownership moves the token.** Finishing deletes the task. Retry, Defer and release all increment `lease_token`. So if the database commits my T3 but the acknowledgement is lost and I retry T3, the second try fails the fence instead of doing the work twice. That's what makes it safe to retry recording through an outage: keep trying until the lease would have expired, then give up and let the task come back.

**Every claim counts as an attempt, so a crash loop still ends (S-11).** If a step kills its worker every time, no result is ever recorded, so the retry check after a result never runs. The check therefore also happens at the start: if the claim is already over the limit, the engine dead-letters without running the handler. The handler gets a callback inside that transaction (`onAttemptsExhaustedWithoutResult`), which is how the webhook side still marks the delivery dead-lettered.

**Giving an attempt back.** Defer ("not now", for example when a circuit is open) and returning a task on shutdown both decrement `attempt` and delete the engine's attempt row, so the retry budget isn't spent. The webhook delivery log keeps its row for an attempt returned at shutdown, though. The HTTP request may already have reached the receiver, and the log should say so. I saw it happen in Compose: attempt 1 appears twice, once unfinished and once with 200.

**Graceful shutdown in containers.** On SIGTERM the worker stops claiming, lets steps finish for `shutdown-grace`, then returns the rest. Docker sends SIGKILL after `stop_grace_period`, which defaults to 10 s, while our grace is 20 s. So Compose now waits 30 s. Without that, Docker would kill the worker before it returned anything, and those tasks would wait out their leases and count an attempt.

**Requeue keeps attempt numbers (ADR 0022).** The design said to reset the attempt count. That would have collided with the unique key on `(workflow, step, attempt)` and made the history ambiguous. Instead `requeued_at_attempt` records where the new budget starts, and the limit counts attempts since then. So the history reads 1, 2, 3 (dead-lettered), then 4, 5.

**503, not 500, when the database is down.** A 500 says "bug". A 503 says "try again later", which is the right message, because ingest is idempotent and a retry is safe. Authentication reads the database inside a servlet filter, which runs before Spring MVC's exception handlers, so the filter maps the error to 503 itself. HikariCP waits 30 s by default for a connection; I set 5 s so clients aren't left hanging. HikariCP takes that value as a plain number of milliseconds, and "5s" fails at startup.

**Checking for virtual-thread pinning (ADR 0015).** On Java 21, a virtual thread that blocks inside `synchronized` pins its carrier thread (JDK 24 fixed this with JEP 491). The test records JFR's `jdk.VirtualThreadPinned` events while two workers with 64 slots each share 16 connections. Up to 112 threads were waiting inside HikariCP at the same moment, and nothing pinned. A test that finds nothing proves little unless it could have found something, so the test pins a thread on purpose first and checks that the recording sees it.

**A test bug found on the way.** An M1 test expected the claim's rows back oldest first. `UPDATE ... RETURNING` promises no order, and it failed once. The claim does pick the oldest tasks; it just doesn't return them in order. The tasks in a batch run concurrently anyway, so the test now checks which tasks were claimed, not their order.

## M4. Protection and security

### Circuit breaker and bulkhead

**Why the circuit lives in PostgreSQL.** Two workers deliver to the same endpoint. If each kept its own in-memory breaker, each would have to discover the outage separately (N workers, N times the failed calls) and each would send its own probe. One row per endpoint gives every worker the same view, it survives restarts, and the row is easy to inspect. The cost is a database read before each delivery, and a write only when something changes.

**Healthy endpoints cost nothing extra on the write side.** A row is created by an endpoint's first counted failure, so a healthy endpoint never has one. The read before the call remembers whether the endpoint was healthy, so a success afterwards doesn't touch the table at all.

**One winner for the probe, without a lock held across the call.** The probe is claimed with a single conditional `UPDATE ... SET state = 'HALF_OPEN', probe_token = probe_token + 1, open_until = now() + probe_lease WHERE state IN ('OPEN', 'HALF_OPEN') AND open_until <= now()`. PostgreSQL row locking means concurrent updates take turns. The first moves `open_until` into the future, so when the others re-check the `WHERE` condition, it no longer matches. Exactly one gets a row back. The test races 16 threads at it. With the `open_until <= now()` condition taken away, all 16 threads won and the test failed, so it does guard the property.

**The probe has a lease too.** If the probing worker dies, the circuit would stay HALF_OPEN forever. So claiming the probe also sets `open_until` to now plus `probe_lease`, and once that passes another worker may claim it, with a new `probe_token`. The outcome of a probe only counts if its token is still current. It's the same fencing idea as the engine's lease token, applied to the circuit.

**Outcomes go through the completion hook.** The circuit is updated in the delivery step's hook, inside the engine's fenced T3, with `SELECT ... FOR UPDATE` on the circuit row. So concurrent outcomes for one endpoint are applied one at a time, none is lost, and an outcome the engine rejects (a zombie's late result) never moves the circuit. The state machine itself is a set of pure functions (`CircuitRules`), so every transition has a unit test without a database.

**What counts as a failure.** No response (timeout or connection error), 5xx or 429. A 400 or 404 is still a failed delivery and is retried, but it means the endpoint is up, so it doesn't push the circuit towards open.

**Deferring instead of failing.** While the circuit is open, the delivery returns `Defer` (built in M3), which gives the attempt back. A long outage doesn't burn through the retry budget, and the delivery log shows no attempt for time spent waiting. The catch: a delivery behind a circuit that never closes would wait forever, and never reach the dead-letter queue where someone could see it.

**A maximum age for waiting (ADR 0024).** Attempts already bound how long a delivery spends *failing*. Nothing bounded how long it spends *waiting*. So before deferring, the step checks the delivery's age; once it's `delivery.max-age` old (default 24h) it returns `Fail` instead, and the engine dead-letters it the normal way. Three details matter:
- The age counts from `coalesce(requeued_at, created_at)`. Without `requeued_at`, a requeued delivery behind a still-open circuit would be dead-lettered again at its first claim, and requeue would be useless.
- A deferral is never scheduled past the deadline. Otherwise a delivery would sit until the circuit's `open_until` (up to `open-cap`) before anyone noticed it had expired.
- The age and "now" both come from the database clock, read with the delivery, so a worker with a wrong clock can't expire deliveries early (INV-6).

The limit only applies where the delivery would be held back. A delivery that can be sent is sent, however old, so this doesn't shorten its retries, and the probe is never thrown away. A count of deferrals would have been simpler, but a count doesn't map to time: a bulkhead deferral is about a second, a circuit deferral up to ten minutes.

**Why a bulkhead as well.** A circuit opens only after N failures. A hanging endpoint takes the full HTTP timeout to produce each failure, and meanwhile it could hold every worker slot. The bulkhead is a semaphore per endpoint per worker (default 8 of the worker's 64 slots). A delivery that can't get a slot is deferred briefly. The slot is taken before the circuit is asked, so a worker that wins the probe always has a slot to send it.

**A test-harness lesson.** I let tests start their own app with extra settings, and at first I appended them to the defaults. Spring doesn't let a repeated `--key=value` override the earlier one; it binds both as one comma-separated value, so `request-timeout=2s,10s` failed to start. The settings are now merged by key.

### Rate limiting

**Token bucket in one picture.** A bucket holds up to `burst` tokens and gains `rate` tokens per second. Each request spends one; below one token, the answer is 429. `burst` allows a short spike after a quiet spell, `rate` caps the sustained speed. Nobody adds tokens on a timer: the level is worked out when a request arrives, from how long it has been since the last update (`min(burst, tokens + rate × elapsed)`).

**Why the tenant buckets are in PostgreSQL.** With in-memory buckets and K API instances, every tenant would get K times its limit. One row per tenant and limit, shared by all instances, stays exact. The whole check is one statement: `INSERT ... ON CONFLICT DO UPDATE SET tokens = refilled - 1 ... WHERE refilled >= 1 RETURNING tokens`. When the `WHERE` is false, PostgreSQL neither updates nor returns the row, so "no row back" means 429. The first request inserts the bucket at `burst - 1`.

**Why one statement and not read-then-write.** If I `SELECT` the level, decide in Java and then `UPDATE`, two requests can both read "1 token left" and both spend it. I checked: with a read-then-write version, 20 concurrent requests against a burst of 3 got more than 3 through, and only the concurrency test noticed. In the upsert, the second request waits on the row lock, then sees the first one's result.

**It runs before the ingest transaction, on its own.** The row lock lasts one statement. It sits in a Spring MVC interceptor, which runs after authentication (so the tenant is known) and before the controller. An interceptor, not a filter, so a database outage goes through the normal exception handler and becomes 503.

**`Retry-After`.** A refused bucket has less than one token, so a token is back within `1/rate` seconds. I send `ceil(1/rate)`, an upper bound, which saves a second query. It's never 0, because "retry after 0 seconds" invites a busy loop.

**The failed-auth throttle is in memory, on purpose.** It's keyed by client address, which the attacker chooses. Putting those keys in PostgreSQL would let an attacker make us write rows. It's checked before the key is looked up, so a blocked address can't make us query the database either, and a valid key from that address is blocked too, like fail2ban. It's a least-recently-used map with a size cap, so memory is bounded; the cost is that an attacker cycling addresses can push others out, and with several API instances each one has its own map.

**`X-Forwarded-For` can be spoofed.** Any client can send that header. It may be believed only when the request comes from a proxy we run. I used Tomcat's built-in `RemoteIpValve` (`server.forward-headers-strategy=native` plus `internal-proxies`) instead of parsing it myself, and it's off by default. A test checks that, by default, a fake header doesn't get past the throttle.

### Outbound URL policy (SSRF)

**What SSRF is.** The tenant gives us a URL and our server makes the request. So an attacker can register `http://169.254.169.254/latest/meta-data/` (the cloud's instance metadata, often holding credentials) or `http://10.0.0.5:5432/`, and make our server talk to our own network. The defence: resolve the host and refuse internal addresses, on save and again before each send.

**Judge the resolved bytes, not the text.** There are many ways to write 127.0.0.1: `2130706433`, `::ffff:127.0.0.1`, `64:ff9b::7f00:1` (NAT64), and whatever the OS resolver accepts. A blocklist of strings always misses one. Whatever the text, the client connects to an address, so the code resolves the host and checks every address it gets back against a table of ranges. Every one, because the client may use any of them.

**`isSiteLocalAddress` is a trap for IPv6.** It means `fec0::/10`, which was deprecated in 2004. The real private IPv6 range is unique-local `fc00::/7` (AWS metadata is `fd00:ec2::254`). Carrier-grade NAT `100.64.0.0/10` has no JDK method at all. So the ranges are written out, and a deliberately broken version without `fc00::/7` failed four tests.

**Redirects.** If we followed redirects, a public endpoint could answer `302 Location: http://169.254.169.254/` and we would follow it past the check. The JDK client never follows them unless told to; the test makes a receiver answer 302 and checks the `Location` is never requested.

**DNS is a network call, so it stays out of transactions.** The first draft checked the URL inside `@Transactional create()`. Spring opens the transaction (and holds a pooled connection) when the method is entered, so a slow DNS server would have held a database connection. Now the check runs first and only the writes run in a `TransactionTemplate`.

**DNS rebinding, measured.** Our check resolves the host, then the HTTP client resolves it again. A hostile DNS server can answer "public" first and "127.0.0.1" second. I tested Spring Boot's `InetAddressFilter`, which ADR 0018 hoped would close this. With the JDK client it is a `ProxySelector` that does its own lookup before the request, so it has the same gap: with the JVM's DNS cache off, a fake resolver got a filtered request through to a local server. With the default 30-second cache both checks held, because the client reused the checked answer. The cache narrows the gap; an egress proxy closes it, because it checks the address it actually connects to.

### API-key lifecycle and tenant suspension

**Several keys per tenant is what makes rotation possible.** With one key, replacing it means a moment where clients hold a key that no longer works. With several: create a new key, move clients over, revoke the old one. A leaked key is stopped the same way, so revoking must always be allowed, even for the last key and the one making the request. A tenant that ends up with no working key (revoked them all, or let them expire) asks the operator, who can issue a new one.

**401 versus 403, and the order of the checks.** The secret is checked first. Only a caller who holds the real secret learns anything more: a revoked or expired key gets 401 like a wrong one, and only a valid key of a suspended tenant gets 403. If a revoked key got 403, whoever found it in an old log would learn it was once real.

**One clock for time comparisons.** "Expired" is decided by PostgreSQL's `now()` when authenticating, so creating a key with an expiry checks `expires_at > now()` in the same `INSERT`, not with the API server's clock. If two clocks are involved, a key can be accepted on create and already expired on first use.

**Writing `last_used_at` without writing on every request.** A write per request would double the database work of a busy key. The design said "remember the last write in memory". Instead, the authentication query, which reads the key row anyway, also returns whether the timestamp is older than a minute, and only then runs an `UPDATE ... WHERE last_used_at <= now() - interval`. That repeated condition matters when two API instances both decide "due" at once: the second `UPDATE` matches no row. No map in memory, so nothing to bound or evict, and it works the same across instances. The cost is that `last_used_at` is only accurate to about a minute.

**Best-effort side effects.** `last_used_at` is information for the tenant, not part of the access decision. If writing it fails, the request still goes ahead and a warning is logged. That is handling the exception, not swallowing it: the choice is deliberate and visible in the log.

**Idempotent revocation.** `SET revoked_at = coalesce(revoked_at, now())` keeps the first revocation time, so a client that retries a `DELETE` after a timeout gets 204 again and changes nothing.

**Suspension takes effect at once, because nothing is cached.** Authentication joins the key to its tenant on every request, so a `PATCH` to `SUSPENDED` applies to the very next request. The cost is one indexed lookup per request; caching keys would save it, but then revocation and suspension would lag by the cache lifetime.

### Signing-secret rotation

**Why two signatures.** The receiver holds a secret, and we can't change both sides at the same instant. So for a while we sign every request with both the old and the new secret and put both in the header (`v1,<a> v1,<b>`). A receiver holding either one finds a signature that verifies, and the tenant can move the receiver to the new secret whenever suits them during the grace period. Signatures are computed at send time, so even a retry of an old delivery carries the current set.

**A shown-once secret changes what "retry" means.** The new secret is returned once and never readable again. If the response is lost, the tenant must rotate again, and the secret their receiver actually holds is the *oldest* one. So the rule is "cap older secrets at now + grace, never extend": a retried rotation leaves that oldest secret on its original deadline. The simpler "keep exactly two" would have ended it on the spot and broken the receiver.

**Bounding a cost the tenant controls.** Each active secret costs an HMAC and a header entry on every delivery, and rotation is cheap to call. So `max-active` (3) caps it, and a rotation over the cap gets 409 with the time the oldest secret expires. A grace of 0 is always allowed, because it ends all the older secrets: that is what you do after a leak.

**The race the row lock prevents.** Two rotations at once, each in READ COMMITTED: each `UPDATE` of the older secrets uses a snapshot from when its statement started, so neither sees the other's newly inserted secret, and both new secrets end up with no expiry. `SELECT ... FOR UPDATE` on the endpoint row makes the second rotation wait for the first to commit; its later statements then see the first one's secret. The concurrency test runs 8 rotations at once. With the lock removed it failed in each of 4 runs.

**Rolling back by throwing.** The limit is checked after the older secrets' expiries are shortened, inside the same `TransactionTemplate`. Throwing the 409 rolls the shortening back, so a refused rotation changes nothing, and the test checks exactly that.

## M5. Chaos suite and metrics

### The chaos harness and the invariant checker

**Why real containers, not threads in one JVM.** The faults that matter are about processes: SIGKILL gives a worker no chance to run `finally` blocks or shutdown hooks, and `docker pause` freezes every thread at once, its heartbeat thread included. You can't fake either faithfully inside one JVM. So each scenario runs the real image, built from the checkout, as separate API and worker containers, with PostgreSQL and the test receiver on one Docker network.

**What the spike settled.** Faults go through the Docker client that Testcontainers already ships (kill, pause, stop, start), so no new library and no dependence on the `docker` CLI for them. The image, though, is built with the CLI, because Testcontainers' `ImageFromDockerfile` got stuck sending the build context, and our Dockerfile needs BuildKit for its Maven cache. One trap: a restarted container gets a *new* host port, and Testcontainers' `getMappedPort` keeps returning the old one. So the harness asks Docker (`inspect`) for the port every time it connects.

**Checking invariants instead of a particular outcome.** After a fault, "what exactly happens" depends on timing: which tasks the dead worker held, which requests were mid-flight. So the test doesn't predict an outcome. It waits until the system is quiet (nothing queued, nothing open), then checks properties that must hold *whatever* the timing: everything accepted finished; nothing recorded twice; the receiver never saw a request that isn't in the delivery log; every DELIVERED delivery really arrived. Duplicates are counted, not forbidden, because at-least-once delivery permits them.

**Testing the tester.** A checker with a bug that always says PASS would make every scenario worthless, and you'd never notice. So one test runs a healthy workload, then breaks the database one way at a time (an accepted event that's missing, a workflow left open, a second completed attempt, a result recorded after a newer claim started, a second 2xx, a status that disagrees, an unlogged request) and expects the matching invariant to fail. On top of that, breaking crash recovery in the engine itself, so expired leases were never reclaimed, made S-1 fail with exactly the dead worker's 30 tasks stuck.

**Where the duplicates in S-1 come from.** The receiver waits a second before answering, so when worker-1 is killed, some of its requests have already reached the receiver. The receiver applies them and answers into a closed connection. The worker never recorded the result, so after the lease expires worker-2 sends them again, with the same `webhook-id`. Those are the duplicates the report counts, and a receiver that deduplicates on `webhook-id` sees each event once.

**Making a scenario fast without changing what it tests.** Leases are 5 s and retries start at 200 ms in chaos runs, set through the same environment variables production would use. The mechanisms are the same, just with shorter clocks.

### S-2 and S-8: a frozen worker, and an acknowledgement that never arrives

**A frozen worker is not a dead one.** `docker pause` stops every thread, but the process, its database connections and its open HTTP requests all survive. That's the dangerous kind of failure: after a long GC pause or a VM stall, the worker carries on as if nothing happened, holding claims it lost long ago. S-2 freezes worker-1 past its lease, lets worker-2 take the tasks over, and wakes worker-1 *while worker-2 is still working on them*. The task rows are still there, so a late write would have something to overwrite.

**Two token checks, at two moments.** When worker-1 wakes, its heartbeat is overdue and runs first. The heartbeat is a fenced write too (`... WHERE lease_token = :token`), and it matches nothing, so the worker stops those steps itself. The second check is the fenced `DELETE` when a result is recorded. That's the one that matters if the worker froze *after* the step finished but *before* recording it, because then no heartbeat comes in between. I can't aim a pause into that gap, so that case is tested deterministically in `WorkflowEngineIT`. In the chaos run I proved each layer by breaking it: with only the heartbeat's check removed, the `DELETE` rejected every late result and S-2 still passed; with both removed, S-2 failed.

**Why I added an ordering check to INV-2.** With both checks removed, the zombie's results landed *first*, and the new owner's were then rejected. The step still had only one COMPLETED attempt and one 2xx, so my original INV-2 checks all passed. The new check uses one fact: a claim moves the token, and a result is recorded only while the token hasn't moved. So for two attempts of one step, the older one must have *finished* before the newer one *started*. Both timestamps come from PostgreSQL's clock, so the workers' clocks don't matter.

**Getting the timing right took three tries, and each failure taught something.** First, the receiver answered quickly enough that worker-2 had finished before worker-1 woke, so the row was gone and the mutation hid behind that. Second, the paused tasks were worker-1's very first deliveries. A cold JVM was still getting ready to send them, so the requests went out only after waking. Fixes: a 10 s receiver delay, a warm-up, and pausing only after the delivery log rows (written just before sending) exist. Lesson: a chaos test that passes under a mutation is not a test of that code. Break the code on purpose and check that the test notices.

**S-8 is the at-least-once trade-off in its plainest form.** No crash at all: the receiver is slow (2 s), our timeout is short (1 s). The receiver applies the event, but we stopped listening, so we record a timeout and retry. The retry is a duplicate. The test checks that the duplicates match the timeouts *exactly*, per delivery, which is what "the acknowledgement was lost, not the delivery" means. And the `webhook-id` is what makes it harmless: when I made the sender mint a new id per attempt, the receiver counted zero duplicates, because every copy looked new, and it applied each one.

### S-5, S-6, S-7 and S-12: a dead endpoint, a deployment, a database outage, no workers at all

**Measuring a bulkhead from the outside.** The bulkhead lives in each worker's memory, so how do I check it from a test? The delivery log has, for every request, a start time from the database and a duration. So for each request I can count how many of the *same worker's* requests to that endpoint had started and not yet ended. One subtlety made me trust the number. The start time is written just *before* the request goes out, and the duration is timed from *after* that write. So a computed interval never ends later than the real request did, and the count can only come out lower than the truth, never higher. If the test sees at most 2, there really were at most 2.

**Two defences that cover for each other.** With only the bulkhead off, one worker had all 8 slots stuck on the hanging endpoint, yet the healthy deliveries hardly noticed. The circuit opened after 5 failures, and the *other* worker still had free slots. With only the circuit off, the bulkhead kept enough slots free. Only with both off did healthy deliveries wait about 11 s instead of 0.2 s. So "healthy latency stayed fine" is a weak test on its own, since one defence hides the loss of the other. That's why S-5 also checks each mechanism directly: the per-worker overlap for the bulkhead, and the circuit actually opening. The latency bound I did keep comes from the configuration, not a number I picked: a delivery stuck behind a hung request waits for it to time out, so no healthy wait may reach one request timeout.

**A graceful shutdown should leave nothing for the lease to clean up.** A crash (S-1) leaves attempt rows with no outcome, and the lease is what eventually recovers them. A SIGTERM shouldn't need the lease at all: the worker stops claiming, gives its steps a grace period, then hands the rest back uncounted. So S-6 checks that *no* attempt is left without an outcome, and that each container exited by itself (status 143 = 128 + SIGTERM's 15), not by Docker's SIGKILL after the deadline (137). Removing the hand-back line made S-6 fail.

**During a database outage, the honest answer is "no".** The API can't commit, so it must not say 202. It says 503, and a client retries with the same idempotency key. Every 202 it did give must be in the database afterwards (INV-1), whether PostgreSQL was stopped cleanly or killed. The workers must ride it out: a failed claim is treated like an empty one, so the worker backs off instead of crashing. In practice the pool's 5 s connection timeout throttles the retries more than the backoff does. And if a worker can't record a result before its lease expires, it gives up, and someone repeats the step. In one run, 44 results were abandoned and the receiver counted 44 duplicates, so every duplicate was accounted for.

**What a SIGKILL of PostgreSQL does and doesn't prove.** Testcontainers runs PostgreSQL with `fsync=off`. That sounds alarming, but killing a *process* doesn't lose the operating system's file cache, so committed WAL survives either way, and PostgreSQL replays it on start. What this can't test is a power cut, where unsynced data is lost. I trust PostgreSQL's fsync for that rather than claiming to have tested it.

**A timer is just a row with a time in it.** With every worker dead for a minute, nothing runs, but nothing is lost either. New deliveries, retries whose backoff ends, and the dead workers' expired leases are all rows in `engine.task` with a `run_at` in the past. When a worker comes back, its ordinary claim query (`run_at <= now()`, oldest first) picks them all up. There's no separate scheduler to recover. To prove the test would notice, I made the claim skip anything more than 20 s overdue, and all 80 tasks stayed stuck.

**Keep one scenario's mechanism out of another's way.** S-12 first failed, not because of a bug, but because the circuit breaker opened after 5 failures and held the other deliveries back. That's correct behaviour, but it's S-5's subject, not S-12's. Turning the threshold up in S-12 keeps each scenario about one thing.

**Not every failure is the system's.** Once, the harness couldn't reach a restarted PostgreSQL from the Mac, though PostgreSQL said it was ready. It was Colima's port forwarding (the VM's forward for the new port), not steadyflow. I couldn't reproduce it in 30 tries. Writing that down, instead of quietly re-running until green, matters because the milestone's bar is three consecutive green runs.

### Metrics: counting what really happened

**A counter inside a transaction can count things that never happened.** When the database goes away, T3 is retried several times and then abandoned. If "completed" were counted inside T3, one result that was never recorded would be counted several times. I broke it on purpose to check: one abandoned result became 9 completions. So the engine counts *after* `transaction.execute` returns, which means after the commit. The circuit breaker's state changes inside the engine's transaction (in the completion hook), so it registers an after-commit callback with Spring's `TransactionSynchronizationManager` instead. A test rolls such a transaction back and expects no count.

**The honest catch.** A commit whose acknowledgement was lost (S-8) did commit, but the engine saw an error. It retries T3, the fence rejects the retry, and the result is counted as a lost lease, not as completed. So metrics are for watching trends, and the database is the truth. The chaos checker reads the database, never the meters.

**One fact, two observers.** The design had one `lease_lost` counter for "crash recoveries and fenced stale writes". But a crashed worker can't count anything: it's dead. Only the worker that later claims the task knows a lease expired. The claim query can tell, because every write that gives a task back clears `lease_owner`. So if `lease_owner` is still set when a task is claimed, the previous owner never gave it back. That's `lease_expired`. A worker finding its *own* lease gone is `lease_lost`, tagged with where it noticed: before the step, while it ran, at recording (the fence), or on shutdown.

**Lateness from the database clock.** `RETURNING` in an `UPDATE ... FROM (subquery)` can read the subquery's columns, which are the row *before* the update. So the claim returns `now() - due.run_at` in the same statement: how late the task was, measured by one clock. Every task is a timer, so this covers new tasks, retries, deferrals and expired leases with one meter.

**Gauges that need a query are refreshed, not computed on each scrape.** If a scrape triggered the query, each scraper would add load, and during an outage every scrape would wait 5 s for a connection. A background refresh every 15 s costs two tiny statements per worker. After a failed refresh it shows NaN rather than the last value, because an old value looks like a current one. Every worker reports the same system-wide number, so a dashboard should take the max, not the sum.

**Labels are a cost.** A tenant label would give one series per tenant, and the number of tenants grows without bound. That's how monitoring systems fall over. Tags here are small fixed sets (outcome, stage, state, limit), and the logs carry the tenant, endpoint and delivery IDs.

**Why a separate management port.** Actuator isn't behind the API-key filter. On the API port, anyone who can reach the API could read the metrics. On port 8081, the API port can go behind the load balancer while 8081 stays on the internal network. Tests prove the API port answers 404 for `/actuator/*`.

**Micrometer in the engine library.** Micrometer is to metrics what SLF4J is to logging: a facade libraries are meant to depend on. The other option was my own `EngineMetrics` interface plus an adapter, but it would have had one real implementation and only renamed things. That's the kind of abstraction CLAUDE.md tells me not to add.

**Three green runs, and what varies between them.** `chaos/run-suite.sh` runs the suite three times from a clean build and writes one table per run, built from the test reports, not from console output. All three passed. The duplicate counts are the interesting part. They move with timing (S-6: 32, 42, 37; S-7: 38, 33, 26), because they depend on how much was in flight at the moment of the fault. S-8 showed 32 three times and I first thought the test fixed that number. A later run had 40. What S-8 fixes is the *relationship*: duplicates equal timed-out attempts, delivery by delivery (32 = 32, then 40 = 40). How many time out depends on timing too. A test that asserted an exact duplicate count there would be flaky; that's why the scenarios report those numbers and assert only what must hold.

**A slow run is a data point, not a verdict.** The full suite once took 532 s; these took about 300 s. Before deciding the fast runs were suspicious, I compared them with solo runs of the same scenarios, which matched. So the slow run was the odd one out. I couldn't find its cause, because its logs were gone, and I wrote that down instead of guessing.

## M6. Retention and load baseline

### Retention: deleting history without deleting the present

**Who runs a scheduled job when there are many workers?** Everyone ticks, and the database picks one. Each worker's timer calls "start the clean-up for this period", and the period's start time is the idempotency key. The first insert wins, and the others hit the unique constraint and get the existing run back. No leader election, no lock service. And if a worker dies mid-clean-up, the run is an ordinary workflow, so its lease expires and another worker carries on.

**Periods from the database clock, counted from the epoch.** `floor(epoch / interval) * interval` gives every process the same boundaries, from one clock, for any interval. Using each worker's own clock could put two workers in different periods at the same moment.

**The engine's loop is my batch loop.** A step has a 60 s timeout. A loop that deletes a million rows could hit it, and it would hold a worker slot the whole time. Instead each step execution deletes one batch, and if the batch was full it returns `Defer(now)`. The engine gives the task back without counting an attempt, and the next claim, by any worker, deletes the next batch. A crash loses at most one uncommitted batch, and other work gets claimed in between.

**Deleting parent and children in one statement.** Data-modifying CTEs delete attempts, steps and the run together. That works because PostgreSQL checks foreign keys at the end of the statement, after all three deletes. `FOR UPDATE SKIP LOCKED` means two clean-ups never fight over a run, and a run being requeued is skipped.

**The race that made the webhook clean-up three statements.** Requeue can move a delivery from DEAD_LETTERED back to PENDING at any moment. If retention decided "finished and old" from a snapshot taken before that commit, it would delete a delivery that is pending again. So retention locks the candidate events, then their deliveries (waiting for a requeue in progress), and *then* checks again. Under READ COMMITTED each statement sees what committed before it started, so the re-check sees the requeue. A test holds a "requeue" open on a second connection and proves retention waits and keeps the event.

**A filter that isn't about safety, but about finishing.** When I removed the first filter ("all deliveries finished") the safety tests still passed, because the re-check alone keeps unfinished events safe. But the filter has another job. Without it, old unfinished events can fill every batch and be dropped by the re-check every time, so the step defers for ever. My first test missed this, because the test app starts a clean-up every second and concurrent runs share candidates through `SKIP LOCKED`. One of them always got a short batch and finished. I had to call the repository on its own to see it. That's a lesson in itself: concurrency in a test can hide a liveness bug.

**Two modules, one window.** The delivery row points at an engine run without a foreign key, and requeue needs both. With separate windows, the engine might delete a run whose delivery is still kept and requeueable. One set of windows, plus the fact that the delivery and its run are made terminal in the same transaction, makes them eligible at the same instant. The leftover gap, between the two clean-up runs, is handled by requeue answering 409.

**What retention changes for users.** An idempotency key is forgotten with its event. After that, the same key creates a new event. That's not a bug but a documented trade-off: remembering keys for ever means keeping something for ever.

### The load baseline: measuring without fooling myself

**Open model, not closed.** A closed load test has N users, each sending a request and waiting for the answer before sending the next. When the server slows down, those users send less, and the slowdown hides itself. That's "coordinated omission": the test politely stops asking while the server struggles. k6's `constant-arrival-rate` executor is an open model. It starts 200 iterations a second whatever the response times, so a slow server shows up as latency. Past the virtual-user (VU) limit it shows up as *dropped iterations*, which k6 counts. That's how run 2's stall became visible: 2,093 dropped, not a quietly lower request rate.

**How many VUs?** Little's law: requests in flight = arrival rate × time each takes. At 200/s and 5 ms that's 1 in flight; at 1.5 s it's 300. So `maxVUs = 1.5 × rate` lets requests take up to 1.5 s before k6 starts dropping. The VU count isn't the load; the arrival rate is.

**Warm-up is excluded, and said so.** The JVMs compile their hot paths in the first seconds. 30 s at the full rate runs first, with its own event type (`load.warmup`), so the SQL can leave those events out and k6's thresholds apply to the measured scenario only. Leaving the warm-up out is fine as long as the README says it was left out.

**One clock.** Delivery latency is `delivery_attempt.started_at − event.created_at`, both written by PostgreSQL's `now()`. If I'd timed it with k6's clock against the receiver's, I'd be measuring clock skew between the host and a container as well. Same idea as the leases (INV-6): when the database is the source of truth, let it be the clock too.

**Median and spread, and keep the bad run.** Three runs, reported as the median and the lowest-to-highest spread. The median is robust: run 2's p99 of 726 ms doesn't move it (14 ms). The spread is honest: it shows that 726 ms happened. Rerunning until I got three clean runs would have been choosing my results. So run 2 stays, with what the logs show: about 12 s in which every client lost the database, 503s rather than false 202s, PostgreSQL logging nothing, starting in the same second the Mac's display woke up. That's a correlation. I wrote it down as one and didn't call it the cause.

**A 503 under stress is the system working.** The 186 failed requests in run 2 weren't lost events. The API couldn't get a connection within 5 s, so it answered 503 and stored nothing, and the client knows to retry. Every 202 that was given ended up delivered. Fast failure plus at-least-once is what makes that safe.

**The latency floor was mine, not the hardware's.** p50 ≈ 50 ms and p95 ≈ 100 ms in every run, at 400 deliveries/s, with the CPUs far from full. After an empty claim, a worker sleeps `poll-interval-min` (100 ms). Work arriving during that sleep waits up to 100 ms, on average about half. The queue samples agree: never more than about 40 due tasks, which is 100 ms of arrivals. I haven't proved it by changing the interval, so it's an inference. But it tells me where the next win is. `LISTEN/NOTIFY` as a wake-up hint on top of polling (ADR 0004) would cut that wait, and polling would stay as the safety net, because notifications aren't stored.

**The test harness can be the bottleneck.** The test receiver kept every request in a `CopyOnWriteArrayList`. That's fine for a chaos test with hundreds of requests, but over a load run it's quadratic: request 200,000 copies 200,000 references. I'd have been measuring my receiver. Before trusting a load number, ask what else is in the path.

**Isolation from my own stack.** The load test runs its own Compose project, `steadyflow-load`, with its own ports, image tag (`:load`), volume and generated credentials. It never reads `deploy/.env`. Before the runs I stopped my own stack's crash-looping containers, because they shared the same 4 CPUs. The summary records which other containers were running, so that noise is visible if it's there.

## M7. Should items

### Delayed steps: a timer is just a row with a later `run_at`

**No scheduler, on purpose.** "Run step 2 an hour after step 1" sounds like it needs a timer service. It doesn't. The completion transaction already inserts the next step's task with `run_at = now()`; a delayed step inserts it with `run_at = now() + delay`. The claim query asks for `run_at <= now()`, so the task is invisible until it's due and then looks like any other. That one choice gives timers leases, fencing, retries and crash recovery without a line of timer-specific code. A separate timer table would have meant two stores to keep consistent; an in-memory scheduler loses every timer on a crash.

**Atomic with the step before it.** The timer row is written in the same transaction as the previous step's result. So either both exist or neither does. There's no window where step 1 is recorded but its timer is lost, or a timer exists for a step whose result rolled back.

**Survives restarts because nothing is in memory.** The worker that scheduled the timer can stop, and the one that runs it may never have heard of the workflow. The test does exactly that: worker 1 runs step 1 and stops; after the delay, a fresh worker 2 claims step 2. If every worker is down when it comes due, it fires when one comes back: late, but never lost.

**The database clock, again.** `run_at` is `now() + delay` in PostgreSQL, so workers with skewed clocks can't fire it early. A detail worth knowing: `now()` is the transaction's start time, so the previous step's `finished_at` and the timer's `run_at` share one `now()` and are exactly `delay` apart. The test can check that with `=` instead of "roughly".

**How late, and why.** An idle worker's poll pause doubles from 100 ms up to `poll-interval-max` (2 s). So a timer that comes due while workers are idle can wait up to about 2 s. Under load the pause stays near 100 ms. That's the same polling floor I found in the load baseline. Lateness is measured from `run_at`, so it's the right number for the F-11 target, but it isn't tagged by task kind, so I can't yet read it for timers alone.

**The delay applies once.** Retries use their own backoff, and a requeue runs at once. Applying the delay again on a retry would make an hour-delayed step that fails transiently wait another hour per attempt. That's a policy, not a bug, so I wrote a test for each and broke the code on purpose to see them fail.

**A bug the clock found.** The full build failed in a retention test from M6, not in anything I'd touched. Both clean-ups deferred to "now" with `Instant.now()`, the worker's clock, and the claim compares against the database's `now()`. The Docker VM's clock had drifted 30 to 70 ms behind the Mac's. I measured it by reading the database's time between two host timestamps and getting a time earlier than the first one. So "now" by the worker was still in the database's future, and the task wasn't due yet. It passed in M6 only because the clocks happened to agree then. That's the same rule as leases (INV-6): any time the database compares against must come from the database. The fix is `StepResult.deferNow()`, a Defer with no time, which the engine fills in with the database's `now()`. The new tests check that the step returns no time at all. So they fail every time against the old code, not only when the clocks drift.

**Fixed per step, not chosen at run time.** The delay is part of the step's definition. A delay computed by the previous step ("wait until the trial ends") is more flexible, but nothing needs it yet, and it would mean a new kind of step result. Simple first; add it when a workflow needs it.

### Replay: sending the same event again, on purpose

**Replay isn't requeue.** Requeue resumes the *same* dead-lettered workflow: same delivery, attempt numbers carrying on. Replay makes a *new* delivery of the same event, with its own workflow, its own attempts and its own max-age, and `replay_of` pointing at the delivery it replays. The event ID stays the same, so the receiver sees the same `webhook-id` and can deduplicate. Replay is for "send it again", even after success; requeue is for "try again after giving up".

**A retried request mustn't make two replays.** `POST .../replay` isn't naturally idempotent, so it needs an `Idempotency-Key`, like ingest. I didn't add a column for it: the engine already makes `(workflow type, idempotency key)` unique, so the run's key is `replay:<delivery>:<key>`. A repeat finds the run that exists and returns its replay. One uniqueness rule, in the layer that already has it.

**Only finished deliveries.** Replaying one still in flight would send it twice at once, racing on the endpoint's circuit and bulkhead. An endpoint that's disabled or deleted would dead-letter the replay at once, so that's a 409 up front instead of a surprise later.

**Two races, one lock order.** A requeue can flip a DEAD_LETTERED delivery to PENDING while the replay is looking at it. Retention can be deleting the event. So the replay locks the event `FOR KEY SHARE`, then the delivery `FOR UPDATE`, then checks the status:
- Locking the delivery waits for a requeue in progress, and the check after it sees PENDING, which gives 409.
- Locking the event waits for a retention in progress. If retention deleted the event, the lock finds nothing, which gives 409. If the replay gets the lock first, retention's `SKIP LOCKED` passes over the event, and after the replay commits, the event has an unfinished delivery, so it isn't a candidate any more.

The order matters as much as the locks. Retention locks events, then deliveries. When I removed the event lock on purpose, the replay held the delivery and its foreign key check waited on the event, while retention held the event and waited to delete the delivery. That's a cycle, and PostgreSQL reported "deadlock detected" and killed the replay. Take locks in the same order everywhere, and a cycle can't form.

**`FOR KEY SHARE` is the gentlest lock that does the job.** It conflicts only with deleting the row or changing its key, which is all retention does. It doesn't block other readers or normal updates. It's also the lock PostgreSQL's own foreign key check takes when inserting a row that references the event.

**A missing index on a self-reference.** `delivery.replay_of` references `delivery.id`. Deleting any delivery makes PostgreSQL check whether some row references it: `SELECT 1 FROM delivery WHERE replay_of = $1`. With no index, that's a full scan per deleted row, and retention deletes a whole batch of events' deliveries at a time. It was already true before replay existed, because the column was in the first schema. I checked with `EXPLAIN` on a generic plan: a sequential scan without the index, an index scan with a partial one (`WHERE replay_of IS NOT NULL`). Partial works because `=` can never match null, so PostgreSQL knows the lookup only needs non-null rows. Lesson: every foreign key wants an index on the *referencing* column if you ever delete from the referenced table.

### Range replay: a big job made of small, restartable transactions

**Don't do it in the request.** "Replay everything that failed last night" could be thousands of deliveries. Looping in the request means a long request, a client timeout, and a retry that starts a second loop. So the request only writes a job row and starts an engine run, and returns 202. The run does one batch per step execution and defers itself while batches come back full: the same trick as retention. The engine's own claim loop *is* the batch loop.

**Where does progress live?** The engine keeps nothing for a step between executions, and a `Defer` carries no output. So the job row holds a keyset cursor, `(created_at, id)` of the last original handled. The point is *which transaction* writes it: the same one as the batch's replays. Either the replays and the cursor move commit together, or neither does. If a worker commits a batch and then crashes before the engine records the result, the step runs again, reads the committed cursor, and starts after it. No double sends, and I didn't have to reason about the crash at all. Compare a cursor stored by the engine *after* the batch: there'd be a window where the replays exist but the cursor hasn't moved.

**Why a cursor and not "find what this job hasn't replayed yet"?** Without one, every batch scans the window from its start, so the whole job costs about n²/batch row visits. And with the `DELIVERED` filter it wouldn't even stop: a replay becomes DELIVERED a moment later, matches again, and gets replayed again. With the cursor check removed on purpose, the test that runs a batch a second time replayed deliveries it had already replayed.

**What "matches" once replays exist.** An event can now have several deliveries to one endpoint: the original and its replays. Matching every row would send an event twice if both the original and an earlier replay failed. Matching originals only would resend an event that a replay already got through. So the rule is: per event, look at the endpoint's *latest* delivery. Nice consequence: replaying the same window twice sends nothing the second time, because the latest of each event is now a delivered replay. And an event whose original was delivered but whose later replay failed *is* picked up, which "originals only" would miss. A test checks exactly that case. A weaker version only checked counts, and it passed with the wrong rule, because the re-check after the lock happened to hide the difference.

**The window ends at the request.** A `to` in the future would keep catching new failures while the job runs, so it's capped at the job's creation time (by the database clock).

**Same locks as single replay, plus one check.** Per delivery: lock the event `FOR KEY SHARE`, then the delivery `FOR UPDATE`, then check. One extra check: is it *still the latest*? Two range replays over the same window both pick a delivery, and both queue for its lock. The first replays it and commits. The second gets the lock, re-reads, sees the new replay, and skips. Under READ COMMITTED each statement sees what committed before it started, so a check *after* the lock is what makes the lock useful.

**Two executions of the same step at once.** A zombie worker whose lease expired could still be running a batch while another worker runs the same step. Each batch locks the job row `FOR UPDATE` first, so they take turns, and the second starts from the first's cursor.

**Pacing.** Replays go into the one queue every tenant shares, and fairness (F-14) isn't built. So there's a pause between full batches, `replay.batch-pause`, taken from the database clock read in the batch. That caps one job at about `batch-size` per pause. That's a ceiling I configured, not a throughput I measured.

**An exception has no hook.** A handler that throws becomes a `Retry` with no hook. So if every attempt throws, the engine dead-letters the run and the job row stays RUNNING for ever. The step catches the exception, logs it, and returns `Retry` with a hook that marks the job FAILED, but only if the decision is DEAD_LETTERED. That isn't swallowing it: the engine still sees the failure and still retries.

**A construction cycle.** The step starts delivery runs, so it needs `WorkflowEngine`. The engine needs the registry, and the registry contains the step's own workflow definition. Neither can be built first. The step takes the engine through a lazy `ObjectProvider`, looked up at its first batch. It's still constructor injection, with no setter and no mutable field.

### Advanced load scenarios: measuring isolation, and a herd I built myself

**Compare a run with itself.** Each run has three phases in the same stack: control, test (the disturbance) and after. The ratio is test p95 / control p95 *within one run*. If the laptop is a bit slower today, both sides of the ratio move, so the drift cancels out. Comparing against last week's baseline would mix the disturbance with whatever else changed. The after phase shows whether things go back to normal, which also catches drift (control and after should match).

**Labels in the data, not in the clock.** The phase is in the event type (`load.test`) and the group is in the endpoint's name (`quiet-t3-e0`). So the SQL can group latencies by phase and group from database timestamps alone. I never need to line up k6's clock with PostgreSQL's.

**Open model.** k6 sends at a fixed arrival rate, whatever the server does. If the server slows down, requests pile up instead of the load politely backing off (which a fixed number of looping users would do, hiding the problem). "Dropped iterations" means k6 ran out of virtual users to keep up the rate, so I check that number before trusting a run.

**Pilots choose the parameters; they aren't results.** I ran short pilots to find a burst that hurts without breaking the harness. A 2-minute 25× burst did break it: Colima's port forwarding reset k6's connections, and up to half of a phase's requests failed. Those numbers measure my laptop's plumbing, not steadyflow. So I reran it with a 30 s burst and kept the bad set, labelled, instead of pretending it didn't happen. Same with stalls I can't explain: they stay in, marked unexplained.

**The herd.** The slow-endpoint scenario missed its target: healthy endpoints got 1.73× slower while one endpoint hung. My own circuit breaker caused it. Every delivery held by an open circuit was deferred to "end of the open period + up to 5 s". So every probe, and the moment the circuit closed, thousands of tasks came due in the same 5 s. Worse, their `run_at` was older than any new delivery's, and the claim is oldest first, so the herd jumped the queue and healthy deliveries waited behind it. Jitter of 5 s is nothing when the backlog is minutes of traffic.

**The fix: spread over the period, not a fixed jitter.** ADR 0030 defers each held delivery to a random time in `[open_until, open_until + open period]`. Deliveries arrived spread out, so now they come back spread out, at about the rate they arrived. The ratio went to 0.98 in all three runs. The jitter has to scale with the thing you're spreading; a fixed few seconds only works for a small crowd.

**Every fix has a bill.** The failing endpoint now gets its backlog over up to one open period after it recovers (the queue took about 2 minutes to drain, not 10 s), and newer deliveries can overtake older ones. I chose that because that endpoint's deliveries are already late, and the healthy endpoints are the ones with a promise to keep. Order was never guaranteed, and receivers deduplicate on `webhook-id`. The bigger fix, a gate key so the claim skips held tasks entirely, changes the engine's schema and still has a herd when the gate opens, so it waits until measured.

**S-9, measured.** With no tenant fairness yet, a noisy tenant at 25× for 30 s made quiet tenants' p95 go from about 100 ms to about 6 s. Nobody starved, because oldest first means a waiting task only moves forward in the line. But "not starved" isn't "not hurt": that's exactly the gap F-14 (round-robin per tenant) is for. When the burst ended, the median went back to normal at once; only the events stuck behind the backlog for the next few seconds were late.

**A thousand tenants cost nothing, for a boring reason.** 990 idle tenants made no difference, because today's claim query doesn't look at tenants at all. That scenario becomes interesting once F-14 adds per-tenant claiming, so it's ready for then.

## M8. Could items

### Tenant fairness: an even share each, then the rest oldest first

**The problem in one line.** Oldest first means a burst from one tenant is "older" than every quiet tenant's next event, so the quiet ones queue behind it. Nobody starves (S-9), but everybody waits out the burst.

**Test the design before building it.** ADR 0013 said to check that `FOR UPDATE SKIP LOCKED` works inside a `LATERAL` subquery before relying on it. It does. But the same spike broke the rest of the design: a `partition` table ordered by "least recently served" fills up with *idle* tenants, because an idle tenant is never served, so it stays least recently served for ever. With 990 idle tenants the claim found nothing. The fix "only tenants with due work" meant one probe per tenant per claim, idle ones included. So I didn't build the approved design. I stopped and wrote ADR 0031.

**The task table already knows who has work.** There's an index on `(partition_key, run_at)`. A recursive query can hop from one key to the next ("give me the first entry with a key greater than the last one"), so it visits one index entry per partition that has a task, however many tasks each has. That's called a loose index scan, and I wrote it by hand as a `WITH RECURSIVE`: a plain `SELECT DISTINCT partition_key` would be free to read every entry. No new table, nothing to keep in sync, idle tenants are invisible because they have no rows.

**Having a row isn't having work.** My first version picked "the next 16 partitions with a task row" and took one *due* task from each. A partition whose only task is delayed, held by an open circuit, or leased by another worker has a row but nothing due. Enough of those in the window and the fair pass claims nothing, and since I skipped the fill pass when the fair pass found nothing, the worker stalled. The fix was free: the first index entry for a key is that partition's *oldest* `run_at`, which the hop reads anyway. Keep only partitions where it's due. I made the test fail on purpose by removing the filter: the stall test claimed 0 of 3, and the race test stalled at 336 of 600, because other workers' leased tasks filled the window. That second one surprised me: the bug needed no delayed steps at all, just concurrency.

**Two passes, two transactions.** Fair pass: the free slots split evenly between the partitions with due work, in rotation, oldest first inside each. Fill pass: the leftover slots, oldest first, which is the old query. The fill pass is what keeps it work-conserving: if the quiet tenants have only one task each, their unused share goes to whoever has work, usually the noisy tenant. They're separate transactions so neither holds locks while the other runs. If the fill pass fails after the fair pass committed, I keep the fair pass's tasks: they're already leased, and throwing them away would leave them idle until their lease expired.

**The cursor lives in the worker's memory.** Each worker remembers the last partition it served and starts after it next time. No shared row, so workers don't fight over it, and a restart just starts the rotation again. The price: fairness is per worker, not global. Two workers might both serve tenant A first. That's fine for "a quiet tenant isn't stuck behind a burst"; it's not a quota.

**My first version was worse than doing nothing.** It took *one* task per partition per claim. I assumed claims were frequent and small. Under load they were rare and big: a worker with 64 free slots and 11 tenants due gave each quiet tenant 1 slot and the noisy tenant the other 53. A quiet tenant needed 40 tasks/s and got about 30, and what it couldn't get queued as the *newest* work, behind the noisy backlog. Quiet tenants went from 59.5× (oldest first) to 83.4×. The lesson: "one each" isn't fair if the claim is big; "an equal share of this claim" is. So now each due partition gets `ceil(free / partitions)`, dealt out in turns (everyone's first task, then everyone's second), and the rounding leftover moves along the rotation.

**Why were claims big? A bug I'd had since M1.** The poll loop treated "no free permit" like "the queue was empty": it slept and doubled the pause, up to 2 s. So a *busy* worker backed off as if it were *idle*, then woke up and grabbed every slot freed meanwhile. I wrote a test first (one permit, 2 s steps): it measured 1.12 s between one step ending and the next starting, almost exactly what the doubling predicts. The fix: wait for a permit (acquire and release a semaphore permit, so the thread blocks until one is free), then claim at once. Busy means "claim as slots free up"; only an empty claim means "back off".

**Two fixes in one run means one number can't credit either.** After both changes the 25× burst measured 1.40×. But the back-off fix also raised throughput a lot: the queue peaked at about 1,200 tasks instead of 10,000. So I can't say how much of the 59.5 → 1.40 is fairness. What I *can* say is the gap inside one run: quiet tenants 128 ms, noisy tenant 2.17 s. Under FIFO they waited the same. Only fairness makes that gap.

**Measure the thing you're guessing about.** I explained the first failure from latencies and rates, which was inference. So I added a meter, `steadyflow.claim.size`, and sampled it in the load runs. That turned "I think claims are big" into a number: about 9 tasks per fair pass during the burst, at up to 180 claim statements a second across both workers. It also showed a cost I hadn't thought of: in steady state the fill pass mostly finds nothing.

**When the new code looks guilty, run the old code the same evening.** Two `many-tenants` runs stalled in their after phase. Before blaming the fair claim, I checked the things I could: claim rate (modest), checkpoint timing (same as M7), and dead index entries (a spike showed it costs once, under a millisecond, because the B-tree marks dead entries as killed on the first scan). Then I ran the M7 code on the same machine that evening: no stall. Then the new code again with PostgreSQL logging slow statements: no stall, no slow claim statement, and the one hiccup was 25 commits waiting on the WAL flush at once, which is disk, not my query. 2 bad runs out of 6 against 0 out of 6 can't convict or clear the change, so the README says exactly that.

**Let the database order its own strings.** The rotation is "keys after the cursor, then wrap round", and the database decides what "after" means using its collation. Java's `String.compareTo` can disagree with that (case, punctuation). So the query numbers the rotation positions itself and returns them, and Java only picks the largest number. Never compare keys in two places with two different rules.

### Sagas: undo the finished steps, newest first

**The problem.** Book a flight, book a hotel, charge the card. The charge fails for good. No database transaction covers an airline, a hotel and a bank, so nothing rolls back for me: I have to undo the bookings myself, as new actions. That's a saga. Each step that changes the outside world can declare an undo (a "compensation"). When a later step fails permanently, the engine runs the undos of the steps that finished, newest first.

**Undos are just tasks.** I didn't build a second engine for them. A compensation is a row in the same task table with `kind = COMPENSATE`, so it gets everything a step already has for free: `SKIP LOCKED` claiming (including the fair claim), the lease, the fencing token, heartbeats, the timeout, retries with backoff, and recovery when a worker dies. The only new logic is deciding *what comes next*: the next earlier step with an undo, or "the run is compensated".

**Only completed steps, and never the failed one.** Steps run one at a time, so when step k fails, steps 0 to k-1 have all completed. The engine walks back from k-1 and skips steps without an undo, such as "send an email". Step k itself isn't undone, because it didn't complete. It may have *partly* happened, though, which is why both handlers and undos must be safe to repeat and must cope with "nothing to undo". I made a test fail on purpose by undoing the failed step too: two tests went red, including the 60-saga concurrency test.

**One at a time, newest first.** Undoing in reverse order matters when steps depend on each other: you cancel the hotel booked against the flight before cancelling the flight. Running undos in parallel would be faster, but it loses that guarantee. ADR 0007 rejected it, and it's still rejected.

**The undo needs its own context and its own key.** A step sees the outputs of the steps before it. An undo needs its *own* step's output, because that's the booking reference to cancel. And the idempotency key matters: a step's key is `workflowId:stepIndex`. If the undo reused it, a downstream service that drops repeats by key would think the cancel was a repeat of the booking and ignore it. So the undo's key is `workflowId:stepIndex:compensate`.

**Its own retry policy too.** An undo often has different limits from the action, for example "keep trying to cancel for an hour". So `withCompensation` takes its own retry policy and timeout. A test proves it: the cancel fails 4 times, more than the step's 3 attempts but within the undo's 5, and it still succeeds.

**The attempt history needed a schema change.** `step_attempt` was unique on (workflow, step, attempt). An undo's attempt 1 is a second "step 1, attempt 1", so it collided. The alternative was to continue the step's numbering into the undo, as requeue does, with no migration. But then the history couldn't tell which attempts were undos. So migration V5 adds a `kind` column and puts it in the key. Adding a column with a constant default is cheap in PostgreSQL, because the table isn't rewritten. Rebuilding the unique index does block writes while it runs. That's fine at our table sizes; on a big table I'd build it `CONCURRENTLY` in a separate migration.

**A failed undo stops for a human.** If an undo fails permanently, the run is dead-lettered half undone. The engine can't guess what to do when "cancel the hotel" says "booking not found". So that step is marked `COMPENSATION_FAILED`, and requeue reads it: resume *undoing* at that step, don't re-run any step, and don't re-undo the ones already done. I kept the run's status as plain `DEAD_LETTERED` on purpose. The dead-letter gauge, retention and the webhook dead-letter list all mean "needs a human" by that status, and a new status would have hidden failed sagas from all three.

**At-least-once, again.** In the lease test, a worker stalls inside the hotel cancel, its lease expires, and a second worker runs the same cancel and records it. When the first worker wakes up, the fence rejects its result. So the cancel ran twice, but the fake hotel saw one key, and the next undo (the flight) was scheduled exactly once. It's the same lesson as M3: fencing protects the engine's state, and idempotency keys protect the outside world.

**An enum value is a public API change.** Adding `Decision.COMPENSATING` and `COMPENSATED` broke the webhook service's compile, because its `switch` over `Decision` is exhaustive. That's the compiler doing its job: the webhook code had to say what it does with a decision it never receives, so it throws, as it already did for `DEFERRED`. It was the only change outside the engine.

### An exception is "no answer", not an answer (ADR 0033)

**The bug.** A handler can end an attempt in three ways: return a result (maybe with a hook), run past its timeout, or throw. The engine turned an exception into a `Retry`, which is fine, but it was a `Retry` with no hook, and the engine still counted it as the handler's own answer. So if the *last* attempt threw, the engine dead-lettered the run and told nobody: no hook ran, because there wasn't one, and the "you gave me nothing" callback didn't run either, because the engine thought it had been given something. The delivery sat at `PENDING` while its run was `DEAD_LETTERED`. The test reproduced exactly that: "expected DEAD_LETTERED but was PENDING".

**The fix is one flag.** The engine already had the idea of a result that didn't come from the handler. It used it for a timeout where the handler ignored the interrupt (ADR 0023), and on the last attempt it calls `onAttemptsExhaustedWithoutResult`. An exception is the same situation: the handler gave me nothing. So `resultOf` now reports an exception as "not from the handler", and the existing code path does the rest. A returned `null` is different: that's the handler's own (wrong) answer, so it stays a `Fail`.

**Why in the engine, not in DeliveryStep.** Range replay already had a catch-all to work around this, and I could have copied it into the delivery step. But then every future handler has to remember the same catch, and forgetting it fails silently, months later, as data that drifts apart. The bug was in the engine's contract, so I fixed it there once. The cost: while retries remain, a delivery whose attempt threw keeps its old status (`PENDING` while a retry is already scheduled). It only catches up when the engine gives up. Nothing depends on that in-between status, so I accepted it.

**How I made the test throw for real.** I didn't want a fake sender in the shared test app. Instead I wrote a URL that `URI.create` rejects (`http://not a host/in`) straight into the endpoint row, which the API would never accept. The real `DeliveryStep` then throws on every attempt, before any request, so the test needs no test double. And it waits for the *engine run* to be dead-lettered, then checks the delivery, so without the fix it fails with a clear mismatch instead of a timeout.

**Tests that already pass still earn their place.** Two of the four new engine tests were green before the fix: "a throw on an earlier attempt doesn't call the callback" and "a lost lease rolls the callback back". They guard against the fix going too far: calling the callback too often, or outside the fenced transaction.

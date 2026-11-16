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

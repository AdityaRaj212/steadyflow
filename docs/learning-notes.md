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

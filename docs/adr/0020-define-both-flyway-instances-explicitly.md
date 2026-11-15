# 0020. Define both Flyway instances explicitly

- Status: Accepted (2026-11-15)
- Date: 2026-11-14

## Context

ADR 0014 gives each module its own schema and its own Flyway history table, with the engine migrated first. It also says "Spring Boot auto-configures one Flyway instance; the second is configured explicitly." Building milestone M0 showed that this wiring is not possible as written.

Verified in the Spring Boot 4.1.2 source:
- `FlywayAutoConfiguration.FlywayConfiguration` is annotated `@ConditionalOnMissingBean(Flyway.class)`. Defining a second `Flyway` bean therefore switches off the auto-configured one, and `spring.flyway.*` properties stop having any effect.
- `FlywayMigrationInitializer` is public. Boot's `FlywayMigrationInitializerDatabaseInitializerDetector` treats every bean of that type as a database initializer, so beans that use the database are created only after all such initializers have run.

Verified in the Flyway 12.4.0 PostgreSQL module: it takes `pg_try_advisory_lock` around migrations. On the Compose stack, three containers started at the same moment. One applied the migrations, and the other two reported the schemas up to date.

## Options considered

1. **Define both Flyway instances and both `FlywayMigrationInitializer` beans explicitly.** The webhook initializer is marked `@DependsOn` the engine initializer.
2. **Keep the auto-configured instance for the engine, and migrate the webhook schema inside a `FlywayMigrationStrategy`.** It keeps `spring.flyway.*`, but it uses a hook meant to customise one migration to run a second one. That is surprising to read.
3. **One Flyway instance managing both schemas.** It is simple, but it leaves one shared history table, which ADR 0014 rejected.

## Decision

Option 1, in `SchemaMigrationConfig` in `webhook-service`. Each instance is configured with its schema as its first (default) schema, its own location and `failOnMissingLocations(true)`. The engine's schema name and migration location are constants in `engine-core` (`EngineSchema`), so the module that owns the migrations also names them. This ADR replaces only the wiring sentence in ADR 0014; the rest of 0014 stands.

## Consequences

- `spring.flyway.*` properties are ignored. A comment in `application.yaml` says so, and any Flyway setting we need becomes code in `SchemaMigrationConfig`.
- The order is fixed and tested. `ApplicationStartupIT` checks that the engine's V1 `installed_on` is earlier than the webhook's. Each migration runs in its own transaction and `installed_on` defaults to `now()`, so an earlier timestamp means the engine migration committed first.
- Every instance migrates at startup, whatever its role. This is safe because of Flyway's advisory lock. Moving migrations into a separate one-off job is possible later if startup migrations become a problem.

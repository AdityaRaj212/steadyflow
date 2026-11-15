# 0014. Plain SQL with Spring JDBC, Flyway migrations, PostgreSQL 18

- Status: Accepted (2026-11-14)
- Date: 2026-11-12

## Context

The system's correctness rests on a few precise SQL statements: `SKIP LOCKED` claims, fenced deletes, and `ON CONFLICT` upserts. The engine must join the caller's transaction during ingest. Schema changes go only through versioned migrations (CLAUDE.md). Each module owns its tables. See [design.md](../design.md), D12.

Verified:
- Spring Boot 4.1 reference: "Spring's `JdbcClient` is auto-configured based on the presence of a `NamedParameterJdbcTemplate`".
- Flyway documentation: "PostgreSQL support is a separate dependency for Flyway", in the `flyway-database-postgresql` module.
- Spring Boot 4 migration guide: Flyway auto-configuration needs `spring-boot-starter-flyway`.
- PostgreSQL versioning page: 18 is the newest supported major version (18.6 current, supported until 14 Nov 2030). 19 is at release candidate.

## Options considered

1. **Spring JDBC (`JdbcClient`) with hand-written SQL, and Flyway with SQL migration files.**
2. **JPA/Hibernate**: hides exactly the SQL that matters most, and dirty checking makes "which statement ran" harder to reason about.
3. **jOOQ**: type-safe, but adds a dependency and code generation for about a dozen queries.
4. **Liquibase**: equivalent to Flyway, but less direct than plain SQL files.

## Decision

Option 1, on **PostgreSQL 18**.
- SQL lives in repository classes (CLAUDE.md).
- **Each module owns a PostgreSQL schema** (`engine`, `webhook`) and has its own Flyway history table, so migration version numbers never collide and ownership is visible in the database.
- Spring Boot auto-configures one Flyway instance; the second is configured explicitly.
- There are no foreign keys across schemas.

## Consequences

- Every important statement can be read and tested directly.
- Mapping rows to objects is hand-written.
- Two Flyway instances must run in a fixed order at startup (engine first). A test covers this.
- Dependencies requested: `spring-boot-starter-jdbc`, `spring-boot-starter-flyway`, `org.flywaydb:flyway-database-postgresql`, `org.postgresql:postgresql`.

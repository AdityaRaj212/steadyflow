# 0002. Use Spring Boot 4.1

- Status: Accepted (2026-11-14)
- Date: 2026-11-12

## Context

The requirements originally fixed Spring Boot 3 ([requirements.md](../requirements.md), section 6). During the Phase 1 review we checked the project's support status:

- Spring Boot is licensed under Apache License 2.0, which allows free commercial use, for every version.
- The official support policy (GitHub wiki, "Supported Versions") says minor versions are supported for at least 12 months and major versions for at least 3 years. A new minor version ships every May and November. The page has no per-version date table.
- endoflife.date (a secondary source; the spring.io support table did not render when fetched) lists 3.5, the last 3.x line, as out of OSS support since 30 Jun 2026, and 4.1 as supported until 31 Jul 2027. "OSS support" means free public patch releases. After it ends, fixes ship only to commercial customers.
- On 2026-11-12, spring.io lists 4.1.2 as the current release. GitHub shows 4.2.0-RC2 (5 Nov) as a pre-release, with no 4.2 GA yet.

The project is new, so there is no 3.x code to migrate.

## Options considered

1. **Stay on 3.5.x**: most tutorials and examples target it. It no longer receives free patches, so we would be building a new system on an unpatched line.
2. **Spring Boot 4.1.x**: the current GA line, with free patches. A major version, with renamed starters, Jackson 3 and Testcontainers 2.
3. **Wait for 4.2.0 GA**: newest, but it is only at release candidate, and the date it goes GA is unknown.

## Decision

Use **Spring Boot 4.1.x**, starting from 4.1.2 (or the latest 4.1 patch when the build file is written in milestone M0), and use the dependency versions it manages unless an ADR says otherwise. A move to 4.2 later is a separate, small ADR.

Versions managed by 4.1.2, as listed on the official dependency-versions page (re-checked in M0, because parts of the page were read through a summary):

| Library | Version |
|---|---|
| Spring Framework | 7.0.x |
| Tomcat | 11.0 |
| Jackson 3 (`tools.jackson`) | 3.1.7 |
| HikariCP | 7.0.2 |
| Flyway (`flyway-core`, `flyway-database-postgresql`) | 12.4.0 |
| PostgreSQL JDBC driver | 42.7.14 |
| Testcontainers | 2.0.5 |
| Micrometer | 1.17.2 |
| JUnit (Jupiter and Platform) | 6.0.3 |

## Consequences

- Starter names follow the Boot 4 migration guide: `spring-boot-starter-webmvc` (the old `spring-boot-starter-web` is deprecated), and `spring-boot-starter-flyway` is needed for Flyway auto-configuration.
- Jackson 3 lives under `tools.jackson` packages (annotations stay under `com.fasterxml.jackson.annotation`). Jackson 2 examples don't apply directly.
- Testcontainers 2 renames artifacts (`testcontainers-postgresql`, `testcontainers-junit-jupiter`) and packages (`org.testcontainers.postgresql`), and drops JUnit 4.
- **JUnit 6, not JUnit 5.** Boot 4.1.2 manages JUnit 6.0.3, but the fixed stack says JUnit 5. Overriding the managed version would mean fighting the platform's tested combination. We use JUnit 6 (the same Jupiter programming model). The owner agreed to this change to the fixed stack on 2026-11-13.
- Much of what is written online, and much recalled from memory, describes Boot 3 or Jackson 2. Every API used is checked against the 4.1 reference documentation.
- Free patches for 4.1 are expected until about July 2027 (per endoflife.date), which covers this project.

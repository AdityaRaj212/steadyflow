# 0019. Chaos and load test harness

- Status: Accepted (2026-11-14)
- Date: 2026-11-12

## Context

Chaos tests must kill workers, freeze them, and stop or kill PostgreSQL mid-run, then check the invariants in requirements section 4 (F-9). Load tests run with k6 on the development laptop under a fixed resource budget, and their results describe that machine only (requirements Q-11). See [design.md](../design.md), sections 6.6, 8 and 9.

Verified:
- Testcontainers 2.0 dropped JUnit 4, prefixes modules with `testcontainers-`, and moves container classes to `org.testcontainers.<module>`. 2.0.5 is current.
- `ComposeContainer` (Compose V2) is part of the core library.
- The Testcontainers documentation pages read describe `start()` and `stop()`, but not pausing or killing a running container, and the Javadoc was not checked.
- k6's latest GitHub release is v2.3.0.

## Options considered

1. **JUnit tests in the `chaos` module using Testcontainers**: PostgreSQL 18, worker containers built from the application image, and the test receiver on one Docker network, with faults injected through Docker.
2. **Shell scripts around `docker compose`**: simple to start, but checking invariants in bash is fragile and the reports are poor.
3. **A chaos tool such as Toxiproxy or Pumba**: more fault types, plus another dependency or container.

## Decision

Option 1:
- Faults are kill (SIGKILL), pause (which freezes the process, for S-2) and stop/start or kill of PostgreSQL.
- They are injected through the Docker client that Testcontainers uses, if its Javadoc confirms it is usable for this. Otherwise the tests call the `docker` CLI.
- Milestone M5 begins with a small spike that settles which approach to use.
- Workers reach PostgreSQL by network alias, so restarts don't change the address they use.
- After each scenario, an invariant checker queries the database and the test receiver's records, prints PASS or FAIL per invariant, and prints the duplicate count.

Load tests:
- k6 runs on the host, outside the Docker VM.
- The Compose stack runs under a fixed colima CPU and memory budget.
- A run script records machine details, configuration and git commit next to each result.
- Delivery latency comes from database timestamps (`delivery_attempt.started_at − event.created_at`).
- Each scenario is repeated 3 times, and the median and spread are reported.

## Consequences

- Chaos results are pass/fail and don't depend on the hardware. Performance numbers describe one laptop and are labelled as such.
- The application image must be built before chaos tests run, which the Maven build arranges.
- Dependencies requested: `org.testcontainers:testcontainers-postgresql` and `org.testcontainers:testcontainers-junit-jupiter`, plus k6 installed on the host (not a Maven dependency).

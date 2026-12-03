# Chaos suite: 3 runs

- Started: 2026-12-03T14:33:44Z
- Commit: 73123aa, working tree clean
- Machine: Mac16,12, 16 GB memory; Docker engine: 4 CPUs, 7.7 GiB memory
- Java: openjdk version "21.0.13" 2026-10-20 LTS
- Each run: `./mvnw -B -pl chaos clean verify -Pchaos`

Result is the JUnit result, which includes the invariant checker and the scenario's own assertions.
Invariants is the checker's verdict alone. Duplicates are deliveries the receiver applied more than once,
which at-least-once delivery permits; they are counted, not hidden.

## Run 1: PASS (414 s, Maven exit code 0)

| Scenario | Test class | Result | Invariants | Duplicates | Time (s) |
|---|---|---|---|---|---|
| S-1-worker-crash | WorkerCrashChaosIT | PASS | PASS | 48 | 24.912 |
| S-12-all-workers-down | AllWorkersDownChaosIT | PASS | PASS | 0 | 75.762 |
| S-2-stalled-worker | StalledWorkerChaosIT | PASS | PASS | 4 | 25.951 |
| S-5-persistent-failure | PersistentFailureChaosIT | PASS | PASS | 11 | 52.219 |
| S-6-restart-all | RestartAllChaosIT | PASS | PASS | 39 | 54.445 |
| S-7-database-outage | DatabaseOutageChaosIT | PASS | PASS | 27 | 47.024 |
| S-8-lost-acknowledgement | LostAcknowledgementChaosIT | PASS | PASS | 32 | 14.994 |
| checker self-test (9 cases) | InvariantCheckerChaosIT | PASS | - | - | 115.554 |

## Run 2: PASS (323 s, Maven exit code 0)

| Scenario | Test class | Result | Invariants | Duplicates | Time (s) |
|---|---|---|---|---|---|
| S-1-worker-crash | WorkerCrashChaosIT | PASS | PASS | 25 | 24.682 |
| S-12-all-workers-down | AllWorkersDownChaosIT | PASS | PASS | 0 | 75.185 |
| S-2-stalled-worker | StalledWorkerChaosIT | PASS | PASS | 4 | 24.305 |
| S-5-persistent-failure | PersistentFailureChaosIT | PASS | PASS | 11 | 51.991 |
| S-6-restart-all | RestartAllChaosIT | PASS | PASS | 42 | 46.243 |
| S-7-database-outage | DatabaseOutageChaosIT | PASS | PASS | 40 | 39.799 |
| S-8-lost-acknowledgement | LostAcknowledgementChaosIT | PASS | PASS | 32 | 13.806 |
| checker self-test (9 cases) | InvariantCheckerChaosIT | PASS | - | - | 42.684 |

## Run 3: PASS (320 s, Maven exit code 0)

| Scenario | Test class | Result | Invariants | Duplicates | Time (s) |
|---|---|---|---|---|---|
| S-1-worker-crash | WorkerCrashChaosIT | PASS | PASS | 48 | 25.572 |
| S-12-all-workers-down | AllWorkersDownChaosIT | PASS | PASS | 0 | 73.357 |
| S-2-stalled-worker | StalledWorkerChaosIT | PASS | PASS | 4 | 25.484 |
| S-5-persistent-failure | PersistentFailureChaosIT | PASS | PASS | 11 | 53.03 |
| S-6-restart-all | RestartAllChaosIT | PASS | PASS | 43 | 49.822 |
| S-7-database-outage | DatabaseOutageChaosIT | PASS | PASS | 28 | 39.582 |
| S-8-lost-acknowledgement | LostAcknowledgementChaosIT | PASS | PASS | 32 | 13.771 |
| checker self-test (9 cases) | InvariantCheckerChaosIT | PASS | - | - | 35.274 |

## Overall

3 of 3 runs passed.

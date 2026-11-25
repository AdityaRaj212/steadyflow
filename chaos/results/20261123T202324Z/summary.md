# Chaos suite: 3 runs

- Started: 2026-11-23T20:23:25Z
- Commit: 0d1a285, working tree with uncommitted changes
- Machine: Mac16,12, 16 GB memory; Docker engine: 4 CPUs, 7.7 GiB memory
- Java: openjdk version "21.0.13" 2026-10-20 LTS
- Each run: `./mvnw -B -pl chaos clean verify -Pchaos`

Result is the JUnit result, which includes the invariant checker and the scenario's own assertions.
Invariants is the checker's verdict alone. Duplicates are deliveries the receiver applied more than once,
which at-least-once delivery permits; they are counted, not hidden.

## Run 1: PASS (301 s, Maven exit code 0)

| Scenario | Test class | Result | Invariants | Duplicates | Time (s) |
|---|---|---|---|---|---|
| S-1-worker-crash | WorkerCrashChaosIT | PASS | PASS | 48 | 24.237 |
| S-12-all-workers-down | AllWorkersDownChaosIT | PASS | PASS | 0 | 75.31 |
| S-2-stalled-worker | StalledWorkerChaosIT | PASS | PASS | 4 | 28.071 |
| S-5-persistent-failure | PersistentFailureChaosIT | PASS | PASS | 11 | 48.406 |
| S-6-restart-all | RestartAllChaosIT | PASS | PASS | 32 | 44.503 |
| S-7-database-outage | DatabaseOutageChaosIT | PASS | PASS | 38 | 38.43 |
| S-8-lost-acknowledgement | LostAcknowledgementChaosIT | PASS | PASS | 32 | 13.161 |
| checker self-test (9 cases) | InvariantCheckerChaosIT | PASS | - | - | 25.994 |

## Run 2: PASS (296 s, Maven exit code 0)

| Scenario | Test class | Result | Invariants | Duplicates | Time (s) |
|---|---|---|---|---|---|
| S-1-worker-crash | WorkerCrashChaosIT | PASS | PASS | 48 | 25.249 |
| S-12-all-workers-down | AllWorkersDownChaosIT | PASS | PASS | 0 | 74.157 |
| S-2-stalled-worker | StalledWorkerChaosIT | PASS | PASS | 4 | 23.711 |
| S-5-persistent-failure | PersistentFailureChaosIT | PASS | PASS | 11 | 47.594 |
| S-6-restart-all | RestartAllChaosIT | PASS | PASS | 42 | 48.64 |
| S-7-database-outage | DatabaseOutageChaosIT | PASS | PASS | 33 | 38.264 |
| S-8-lost-acknowledgement | LostAcknowledgementChaosIT | PASS | PASS | 32 | 14.029 |
| checker self-test (9 cases) | InvariantCheckerChaosIT | PASS | - | - | 20.057 |

## Run 3: PASS (302 s, Maven exit code 0)

| Scenario | Test class | Result | Invariants | Duplicates | Time (s) |
|---|---|---|---|---|---|
| S-1-worker-crash | WorkerCrashChaosIT | PASS | PASS | 48 | 25.203 |
| S-12-all-workers-down | AllWorkersDownChaosIT | PASS | PASS | 0 | 73.431 |
| S-2-stalled-worker | StalledWorkerChaosIT | PASS | PASS | 4 | 27.614 |
| S-5-persistent-failure | PersistentFailureChaosIT | PASS | PASS | 11 | 48.037 |
| S-6-restart-all | RestartAllChaosIT | PASS | PASS | 37 | 49.803 |
| S-7-database-outage | DatabaseOutageChaosIT | PASS | PASS | 26 | 36.229 |
| S-8-lost-acknowledgement | LostAcknowledgementChaosIT | PASS | PASS | 32 | 17.224 |
| checker self-test (9 cases) | InvariantCheckerChaosIT | PASS | - | - | 20.418 |

## Overall

3 of 3 runs passed.

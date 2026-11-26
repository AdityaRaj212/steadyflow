# Chaos suite: 1 runs

- Started: 2026-11-25T20:22:26Z
- Commit: 96e6b42, working tree with uncommitted changes
- Machine: Mac16,12, 16 GB memory; Docker engine: 4 CPUs, 7.7 GiB memory
- Java: openjdk version "21.0.13" 2026-10-20 LTS
- Each run: `./mvnw -B -pl chaos clean verify -Pchaos`

Result is the JUnit result, which includes the invariant checker and the scenario's own assertions.
Invariants is the checker's verdict alone. Duplicates are deliveries the receiver applied more than once,
which at-least-once delivery permits; they are counted, not hidden.

## Run 1: PASS (295 s, Maven exit code 0)

| Scenario | Test class | Result | Invariants | Duplicates | Time (s) |
|---|---|---|---|---|---|
| S-1-worker-crash | WorkerCrashChaosIT | PASS | PASS | 32 | 23.405 |
| S-12-all-workers-down | AllWorkersDownChaosIT | PASS | PASS | 0 | 75.257 |
| S-2-stalled-worker | StalledWorkerChaosIT | PASS | PASS | 4 | 26.263 |
| S-5-persistent-failure | PersistentFailureChaosIT | PASS | PASS | 11 | 48.083 |
| S-6-restart-all | RestartAllChaosIT | PASS | PASS | 16 | 44.957 |
| S-7-database-outage | DatabaseOutageChaosIT | PASS | PASS | 30 | 38.722 |
| S-8-lost-acknowledgement | LostAcknowledgementChaosIT | PASS | PASS | 40 | 14.161 |
| checker self-test (9 cases) | InvariantCheckerChaosIT | PASS | - | - | 20.424 |

## Overall

1 of 1 runs passed.

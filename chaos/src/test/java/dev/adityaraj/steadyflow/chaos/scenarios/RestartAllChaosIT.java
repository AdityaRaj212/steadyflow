package dev.adityaraj.steadyflow.chaos.scenarios;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import dev.adityaraj.steadyflow.chaos.harness.ChaosStack;
import dev.adityaraj.steadyflow.chaos.harness.InvariantChecker;
import dev.adityaraj.steadyflow.chaos.harness.Workload;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

/**
 * S-6: the whole system restarts mid-run, as in a deployment. The API and both workers get SIGTERM together,
 * then PostgreSQL is stopped, and everything is started again in dependency order, as Compose would. The test
 * receiver stays up: it stands for the outside world, and its records are what the invariants are checked
 * against.
 *
 * <p>On SIGTERM a worker stops claiming, lets its steps run for the shutdown grace (2 s here), then returns the
 * unfinished ones to the queue without counting the attempt (design.md 5.3). The receiver takes 8 s to answer,
 * so most steps are still waiting when the grace ends, and this path is the one exercised. A returned task
 * leaves nothing behind for a lease to clean up: no attempt row is left without an outcome, unlike after a
 * crash (S-1). Requests already sent are still applied by the receiver, so their repeats after the restart are
 * duplicates, and counted.
 */
class RestartAllChaosIT {

    private static final String SCENARIO = "S-6-restart-all";
    private static final Duration RECEIVER_HANG = Duration.ofSeconds(8);
    /** Docker's SIGKILL deadline: far longer than the shutdown grace plus the release timeout. */
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(30);
    /** The JVM's exit status after it handled SIGTERM itself (128 + 15); 137 would mean Docker had to SIGKILL it. */
    private static final long EXITED_ON_SIGTERM = 143;
    private static final String IN_PROGRESS = """
            SELECT count(*) FROM engine.step_attempt WHERE worker_id LIKE 'worker-%d-%%' AND outcome IS NULL
            """;
    private static ChaosStack stack;

    @BeforeAll
    static void start() {
        Map<String, String> settings = ChaosStack.chaosDefaults();
        settings.put("STEADYFLOW_WORKER_SHUTDOWN_GRACE", "2s");
        settings.put("STEADYFLOW_WORKER_RELEASE_TIMEOUT", "3s");
        stack = ChaosStack.start(SCENARIO, 2, RECEIVER_HANG, settings);
    }

    @AfterAll
    static void stop() {
        if (stack != null) {
            stack.close();
        }
    }

    @Test
    void afterAFullRestartNothingIsLostAndShutdownLeftNothingForALeaseToCleanUp() throws Exception {
        Workload workload = Workload.create(stack, 2, 2, "HANG");
        List<GenericContainer<?>> apps = new ArrayList<>(List.of(stack.api()));
        apps.addAll(stack.workers());

        Map<String, Long> exitCodes = new LinkedHashMap<>();
        long inProgressAtStop;
        try (Workload.Background ignored = workload.postInBackground(Duration.ofMillis(200))) {
            stack.awaitAtLeast("SELECT least((" + IN_PROGRESS.formatted(1) + "), (" + IN_PROGRESS.formatted(2) + "))", 5,
                    Duration.ofSeconds(30));
            inProgressAtStop = stack.count("SELECT count(*) FROM engine.step_attempt WHERE outcome IS NULL");

            // The application containers stop together, then the database, as Compose stops them.
            CompletableFuture.allOf(apps.stream()
                    .map(app -> CompletableFuture.runAsync(() -> stack.stop(app, STOP_TIMEOUT)))
                    .toArray(CompletableFuture[]::new)).join();
            for (GenericContainer<?> app : apps) {
                exitCodes.put(stack.name(app), stack.state(app).exitCode());
            }
            stack.stop(stack.postgres(), STOP_TIMEOUT);

            stack.restart(stack.postgres());
            for (GenericContainer<?> app : apps) {
                stack.restart(app);
            }
            ChaosStack.sleep(Duration.ofSeconds(2));  // a little traffic after the restart too
        }
        // Requests the receiver was still holding at the restart; let them finish and be recorded.
        ChaosStack.sleep(RECEIVER_HANG.plusSeconds(1));

        long returned = workers("task returned unfinished on shutdown");
        long notReturned = workers("worker stopped before every task was returned") + workers("could not return task");
        InvariantChecker.Report report = new InvariantChecker(stack, workload.receiver()).check(SCENARIO,
                workload.accepted(), Duration.ofSeconds(120), List.of(
                        inProgressAtStop + " attempts in progress when SIGTERM was sent",
                        "workers' logs: " + returned + " tasks returned unfinished on shutdown; " + notReturned
                                + " lines saying a task was left for its lease to expire",
                        "exit codes after SIGTERM: " + exitCodes,
                        "API responses by status (0: no response): " + workload.statuses(),
                        workload.accepted().size() + " events accepted, " + workload.rejected() + " not accepted"));
        assertThat(report.passed()).as(report.render()).isTrue();

        assertThat(exitCodes).as("every application container shut down by itself on SIGTERM")
                .allSatisfy((name, code) -> assertThat(code).as(name).isEqualTo(EXITED_ON_SIGTERM));
        assertThat(returned).as("tasks returned unfinished on shutdown").isPositive();
        assertThat(notReturned).as("tasks left for their leases to expire").isZero();
        // A killed worker leaves attempts without an outcome (S-1). A stopped one finished or returned each of its own.
        assertThat(stack.count("SELECT count(*) FROM engine.step_attempt WHERE outcome IS NULL"))
                .as("attempts left without an outcome").isZero();
        for (GenericContainer<?> worker : stack.workers()) {
            assertThat(ChaosStack.logLines(worker, "worker started:")).as("worker processes started in " + stack.name(worker))
                    .isEqualTo(2);
        }
    }

    private static long workers(String text) {
        return stack.workers().stream().mapToLong(w -> ChaosStack.logLines(w, text)).sum();
    }
}

package dev.adityaraj.steadyflow.chaos.scenarios;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

import dev.adityaraj.steadyflow.chaos.harness.ChaosStack;
import dev.adityaraj.steadyflow.chaos.harness.InvariantChecker;
import dev.adityaraj.steadyflow.chaos.harness.Workload;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

/**
 * S-7: PostgreSQL goes away mid-run, twice: first a clean stop, then SIGKILL, which makes it recover from its
 * write-ahead log on the next start. Each outage lasts 10 s, twice the lease, while events keep arriving.
 * <ul>
 *   <li>The API must not accept what it can't commit: during an outage it answers 503 (design.md 5.3), and
 *       every event it did accept (202) must be there afterwards (INV-1).</li>
 *   <li>The workers must ride it out: a failed claim counts as an empty one and the worker backs off, so no
 *       process exits or restarts. A finished step whose result can't be recorded is retried until its lease
 *       would have expired, then abandoned; another worker repeats it later, a duplicate that is counted.</li>
 * </ul>
 * A SIGKILL of the database process loses nothing committed, because the data survives in the container's
 * file system and PostgreSQL replays its log. This is not a power cut: the operating system's cache survives.
 */
class DatabaseOutageChaosIT {

    private static final String SCENARIO = "S-7-database-outage";
    private static final Duration OUTAGE = Duration.ofSeconds(10);
    private static final String DELIVERED = "SELECT count(*) FROM webhook.delivery WHERE status = 'DELIVERED'";
    private static ChaosStack stack;

    @BeforeAll
    static void start() {
        // The receiver answers after 1 s, so many results are waiting to be recorded when the database goes.
        stack = ChaosStack.start(SCENARIO, 2, Duration.ofSeconds(1), ChaosStack.chaosDefaults());
    }

    @AfterAll
    static void stop() {
        if (stack != null) {
            stack.close();
        }
    }

    @Test
    void theApiRefusesWhatItCannotCommitAndTheWorkersRideOutBothOutages() throws Exception {
        Workload workload = Workload.create(stack, 2, 2, "HANG");
        List<GenericContainer<?>> apps = new ArrayList<>(List.of(stack.api()));
        apps.addAll(stack.workers());
        Map<String, String> startedAt = new HashMap<>();
        apps.forEach(app -> startedAt.put(stack.name(app), stack.state(app).startedAt()));

        Map<String, SortedMap<Integer, Integer>> answersDuringOutage = new LinkedHashMap<>();
        try (Workload.Background ignored = workload.postInBackground(Duration.ofMillis(100))) {
            stack.awaitAtLeast(DELIVERED, 20, Duration.ofSeconds(30));
            answersDuringOutage.put("stop", outage(workload, () -> stack.stop(stack.postgres(), Duration.ofSeconds(10))));

            // Working again between the outages.
            stack.awaitAtLeast(DELIVERED, stack.count(DELIVERED) + 20, Duration.ofSeconds(60));
            answersDuringOutage.put("kill", outage(workload, () -> stack.kill(stack.postgres())));

            stack.awaitAtLeast(DELIVERED, stack.count(DELIVERED) + 20, Duration.ofSeconds(60));
        }

        long claimFailures = workers("claim failed, backing off");
        long heartbeatFailures = workers("heartbeat failed");
        long recordRetries = workers("could not record result, database unavailable");
        long abandoned = workers("result abandoned, database unavailable");
        InvariantChecker.Report report = new InvariantChecker(stack, workload.receiver()).check(SCENARIO,
                workload.accepted(), Duration.ofSeconds(120), List.of(
                        "two outages of " + OUTAGE.toSeconds() + " s each, a clean stop and then SIGKILL",
                        "API responses by status during each outage (0: no response): " + answersDuringOutage,
                        "API responses by status over the whole run: " + workload.statuses(),
                        "workers' logs: " + claimFailures + " failed claims, " + heartbeatFailures + " failed heartbeats, "
                                + recordRetries + " retries to record a result, " + abandoned + " results abandoned",
                        workload.accepted().size() + " events accepted, " + workload.rejected() + " not accepted"));
        assertThat(report.passed()).as(report.render()).isTrue();

        answersDuringOutage.forEach((how, answers) -> {
            assertThat(answers).as("API answers while the database was down (" + how + ")").containsKey(503);
            assertThat(answers.keySet()).as("API answers while the database was down (" + how + ")")
                    .isSubsetOf(202, 503);
        });
        for (GenericContainer<?> app : apps) {
            ChaosStack.State state = stack.state(app);
            assertThat(state.running()).as(stack.name(app) + " is still running").isTrue();
            assertThat(state.startedAt()).as(stack.name(app) + " was never restarted").isEqualTo(startedAt.get(stack.name(app)));
        }
        for (GenericContainer<?> worker : stack.workers()) {
            assertThat(ChaosStack.logLines(worker, "worker started:")).as(stack.name(worker) + " started once").isEqualTo(1);
        }
        assertThat(claimFailures).as("workers noticed the outages").isPositive();
        assertThat(stack.count("SELECT count(*) FROM webhook.delivery WHERE status <> 'DELIVERED'"))
                .as("deliveries not DELIVERED in the end").isZero();
    }

    /**
     * Takes the database down with {@code fault}, keeps it down for {@link #OUTAGE}, starts it again, and returns
     * how the API answered meanwhile. A request sent just before the fault may still have committed and got 202.
     */
    private static SortedMap<Integer, Integer> outage(Workload workload, Runnable fault) {
        SortedMap<Integer, Integer> before = workload.statuses();
        fault.run();
        ChaosStack.sleep(OUTAGE);
        SortedMap<Integer, Integer> during = new TreeMap<>();
        workload.statuses().forEach((status, n) -> {
            int added = n - before.getOrDefault(status, 0);
            if (added > 0) {
                during.put(status, added);
            }
        });
        stack.restart(stack.postgres());
        return during;
    }

    private static long workers(String text) {
        return stack.workers().stream().mapToLong(w -> ChaosStack.logLines(w, text)).sum();
    }
}

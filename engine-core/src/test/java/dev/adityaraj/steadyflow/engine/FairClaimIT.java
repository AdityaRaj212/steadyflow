package dev.adityaraj.steadyflow.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import dev.adityaraj.steadyflow.engine.internal.ClaimedTask;
import dev.adityaraj.steadyflow.engine.internal.TaskKind;
import dev.adityaraj.steadyflow.engine.testing.EngineTestDatabase;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The fair claim (F-14, ADR 0031): the free slots split evenly between partitions with due work, then fill oldest first. */
class FairClaimIT {

    private static final Duration LEASE = Duration.ofMinutes(5);

    private static EngineTestDatabase db;

    @BeforeAll
    static void startDatabase() {
        db = new EngineTestDatabase();
    }

    @AfterAll
    static void stopDatabase() {
        db.close();
    }

    @BeforeEach
    void reset() {
        db.reset();
    }

    @Test
    void quietPartitionsGetASlotInTheNextClaimWhateverAnotherPartitionsBacklog() {
        insertTasks("noisy", 200, "-10 minutes");
        for (int i = 0; i < 5; i++) {
            insertTasks("quiet-" + i, 1, "0 seconds");
        }

        List<ClaimedTask> claimed = claimer("w1").claim(16, LEASE);

        // Oldest first would have given all 16 slots to the older backlog.
        assertThat(countByPartition(claimed))
                .containsEntry("noisy", 11L)
                .containsKeys("quiet-0", "quiet-1", "quiet-2", "quiet-3", "quiet-4")
                .hasSize(6);
        assertThat(claimed).hasSize(16);
    }

    @Test
    void aClaimsSlotsAreSplitEvenlyBetweenThePartitionsWithDueWork() {
        // Oldest first would give all 16 to the older backlog, and one task per partition would give it 13.
        insertTasks("noisy", 200, "-10 minutes");
        for (int i = 0; i < 3; i++) {
            insertTasks("quiet-" + i, 10, "0 seconds");
        }

        List<ClaimedTask> claimed = claimer("w1").claim(16, LEASE);

        assertThat(countByPartition(claimed)).containsOnly(
                Map.entry("noisy", 4L), Map.entry("quiet-0", 4L), Map.entry("quiet-1", 4L), Map.entry("quiet-2", 4L));
    }

    @Test
    void theRoundingRemainderMovesOnAlongTheRotation() {
        for (String partition : List.of("a", "b", "c", "d")) {
            insertTasks(partition, 20, "0 seconds");
        }
        FairClaimer claimer = claimer("w1");

        // 10 slots, 4 partitions: 2 each, and the 2 left over go to the next 2 in the rotation.
        Map<String, Long> first = countByPartition(claimer.claim(10, LEASE));
        Map<String, Long> second = countByPartition(claimer.claim(10, LEASE));

        assertThat(first).containsOnly(Map.entry("a", 3L), Map.entry("b", 3L), Map.entry("c", 2L), Map.entry("d", 2L));
        assertThat(second).containsOnly(Map.entry("a", 2L), Map.entry("b", 2L), Map.entry("c", 3L), Map.entry("d", 3L));
    }

    @Test
    void aLonePartitionGetsEveryFreeSlot() {
        insertTasks("only", 50, "0 seconds");

        List<ClaimedTask> claimed = claimer("w1").claim(16, LEASE);

        assertThat(claimed).hasSize(16).allSatisfy(task -> assertThat(task.partitionKey()).isEqualTo("only"));
    }

    @Test
    void eachPassRecordsHowManyTasksItClaimed() {
        insertTasks("noisy", 20, "-1 minute");
        insertTasks("quiet", 1, "0 seconds");
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        FairClaimer claimer = new FairClaimer(db.tasks, "w1", new EngineMetrics(registry));

        claimer.claim(10, LEASE);

        // 10 slots, 2 partitions: up to 5 each. The quiet one has only 1, so the fill pass takes the other 4.
        DistributionSummary fair = registry.get(EngineMetrics.CLAIM_SIZE).tag("pass", "fair").summary();
        DistributionSummary fill = registry.get(EngineMetrics.CLAIM_SIZE).tag("pass", "fill").summary();
        assertThat(fair.count()).isEqualTo(1);
        assertThat(fair.totalAmount()).isEqualTo(6);
        assertThat(fill.count()).isEqualTo(1);
        assertThat(fill.totalAmount()).isEqualTo(4);
    }

    @Test
    void withMorePartitionsDueThanFreeSlotsSuccessiveClaimsServeThemInRotation() {
        for (int p = 1; p <= 5; p++) {
            insertTasks("p" + p, 2, "0 seconds");
        }
        FairClaimer claimer = claimer("w1");

        List<List<String>> rounds = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            rounds.add(claimer.claim(2, LEASE).stream().map(ClaimedTask::partitionKey).sorted().toList());
        }

        // Two slots, five partitions: one each for the next two in the rotation, and the third claim wraps round.
        assertThat(rounds).containsExactly(List.of("p1", "p2"), List.of("p3", "p4"), List.of("p1", "p5"));
    }

    @Test
    void partitionsHoldingOnlyDelayedOrLeasedTasksDontBlockAPartitionWithDueWork() {
        // They sort before the due partition and outnumber the free slots, so a window of "partitions with a task
        // row" would be full of them, claim nothing, and skip the fill pass: a stall (ADR 0031, Context item 6).
        for (int i = 0; i < 20; i++) {
            insertTasks("a-delayed-" + String.format("%02d", i), 1, "+1 day");
        }
        for (int i = 0; i < 5; i++) {
            insertTasks("b-leased-" + i, 1, "0 seconds");
        }
        assertThat(db.tasks.claim("another-worker", 5, LEASE)).hasSize(5);
        insertTasks("z-due", 3, "0 seconds");

        List<ClaimedTask> claimed = claimer("w1").claim(16, LEASE);

        assertThat(claimed).hasSize(3).allSatisfy(task -> assertThat(task.partitionKey()).isEqualTo("z-due"));
    }

    @Test
    void partitionsWithoutTasksTakeNoSlot() {
        // Tenants with finished workflows and nothing queued: the engine knows them only from workflow_run.
        for (int i = 0; i < 1_000; i++) {
            String partition = "idle-" + i;
            UUID workflowId = UUID.randomUUID();
            db.workflows.insertIfAbsent(workflowId, "t", workflowId.toString(), partition, "{}");
        }
        insertTasks("busy-1", 1, "0 seconds");
        insertTasks("busy-2", 1, "0 seconds");

        List<ClaimedTask> claimed = claimer("w1").claim(16, LEASE);

        assertThat(claimed).extracting(ClaimedTask::partitionKey).containsExactlyInAnyOrder("busy-1", "busy-2");
    }

    @Test
    void aClaimFindingNothingDueClaimsNothing() {
        insertTasks("later", 3, "+1 hour");

        assertThat(claimer("w1").claim(16, LEASE)).isEmpty();
    }

    @Test
    void concurrentFairClaimersNeverClaimTheSameTaskTwice() throws Exception {
        int taskCount = 600;
        int claimers = 8;
        // One large partition and many small ones, so both passes run and contend.
        insertTasks("noisy", 300, "-1 minute");
        for (int i = 0; i < 300; i++) {
            insertTasks("p" + (i % 30), 1, "0 seconds");
        }

        Map<Long, String> owners = new ConcurrentHashMap<>();
        List<Long> duplicates = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(claimers);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (int c = 0; c < claimers; c++) {
                String workerId = "worker-" + c;
                FairClaimer claimer = claimer(workerId);
                results.add(pool.submit(() -> {
                    int total = 0;
                    while (true) {
                        List<ClaimedTask> claimed = claimer.claim(7, LEASE);
                        if (claimed.isEmpty()) {
                            return total;
                        }
                        for (ClaimedTask task : claimed) {
                            if (owners.putIfAbsent(task.id(), workerId) != null) {
                                synchronized (duplicates) {
                                    duplicates.add(task.id());
                                }
                            }
                        }
                        total += claimed.size();
                    }
                }));
            }
            int claimedTotal = 0;
            for (Future<Integer> result : results) {
                claimedTotal += result.get(60, TimeUnit.SECONDS);
            }
            assertThat(duplicates).isEmpty();
            assertThat(claimedTotal).isEqualTo(taskCount);
            assertThat(owners).hasSize(taskCount);
        } finally {
            pool.shutdownNow();
        }
        Long leased = db.jdbc.sql("SELECT count(*) FROM engine.task WHERE run_at > now() AND lease_token = 1 AND attempt = 1")
                .query(Long.class).single();
        assertThat(leased).isEqualTo(taskCount);
    }

    /** Inserts {@code count} tasks in one partition, due at now() plus {@code runAtOffset} (a PostgreSQL interval). */
    private void insertTasks(String partitionKey, int count, String runAtOffset) {
        db.transaction.executeWithoutResult(status -> {
            for (int i = 0; i < count; i++) {
                UUID workflowId = UUID.randomUUID();
                db.workflows.insertIfAbsent(workflowId, "t", workflowId.toString(), partitionKey, "{}");
                db.tasks.insert(workflowId, 0, TaskKind.EXECUTE, partitionKey);
            }
            db.jdbc.sql("UPDATE engine.task SET run_at = now() + CAST(:offset AS interval) WHERE partition_key = :p")
                    .param("offset", runAtOffset)
                    .param("p", partitionKey)
                    .update();
        });
    }

    private static FairClaimer claimer(String workerId) {
        return new FairClaimer(db.tasks, workerId, EngineTestDatabase.metrics());
    }

    private static Map<String, Long> countByPartition(List<ClaimedTask> claimed) {
        return claimed.stream().collect(Collectors.groupingBy(ClaimedTask::partitionKey, Collectors.counting()));
    }
}

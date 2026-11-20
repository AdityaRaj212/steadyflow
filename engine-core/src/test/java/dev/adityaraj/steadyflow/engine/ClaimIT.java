package dev.adityaraj.steadyflow.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import dev.adityaraj.steadyflow.engine.internal.ClaimedTask;
import dev.adityaraj.steadyflow.engine.internal.TaskKind;
import dev.adityaraj.steadyflow.engine.testing.EngineTestDatabase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The claim query under contention (S-3) and the lease it leaves behind. */
class ClaimIT {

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
    void concurrentClaimersNeverClaimTheSameTaskTwice() throws Exception {
        int taskCount = 500;
        int claimers = 8;
        for (int i = 0; i < taskCount; i++) {
            insertDueTask("p" + (i % 10));
        }

        ConcurrentHashMap<Long, String> owners = new ConcurrentHashMap<>();
        List<Long> duplicates = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(claimers);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (int c = 0; c < claimers; c++) {
                String workerId = "worker-" + c;
                results.add(pool.submit(() -> {
                    int total = 0;
                    while (true) {
                        List<ClaimedTask> claimed = db.tasks.claim(workerId, 7, Duration.ofMinutes(5));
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

        // Every task is now leased: no longer due, token bumped, attempt counted.
        assertThat(db.tasks.claim("late", 100, Duration.ofMinutes(5))).isEmpty();
        Long leased = db.jdbc.sql("SELECT count(*) FROM engine.task WHERE run_at > now() AND lease_token = 1 AND attempt = 1")
                .query(Long.class).single();
        assertThat(leased).isEqualTo(taskCount);
    }

    @Test
    void claimsOldestFirstAndOnlyUpToTheLimit() {
        UUID first = insertDueTask("a");
        UUID second = insertDueTask("a");
        UUID third = insertDueTask("a");
        // Make the second one the oldest.
        db.jdbc.sql("UPDATE engine.task SET run_at = now() - interval '1 minute' WHERE workflow_id = :id")
                .param("id", second).update();

        List<ClaimedTask> claimed = db.tasks.claim("w", 2, Duration.ofMinutes(1));

        // The two oldest are the ones claimed. UPDATE ... RETURNING promises no row order, and a batch's tasks
        // run concurrently anyway, so only membership is checked.
        assertThat(claimed).extracting(ClaimedTask::workflowId).containsExactlyInAnyOrder(second, first);
        assertThat(claimed).allSatisfy(task -> {
            assertThat(task.kind()).isEqualTo(TaskKind.EXECUTE);
            assertThat(task.partitionKey()).isEqualTo("a");
            assertThat(task.attempt()).isEqualTo(1);
            assertThat(task.leaseToken()).isEqualTo(1);
        });
        assertThat(db.tasks.claim("w", 10, Duration.ofMinutes(1))).extracting(ClaimedTask::workflowId).containsExactly(third);
    }

    @Test
    void fencedWritesFailOnceTheTokenMoves() {
        insertDueTask("a");
        ClaimedTask mine = db.tasks.claim("w1", 1, Duration.ofMinutes(1)).getFirst();
        // Simulate the lease expiring and another worker claiming the task.
        db.jdbc.sql("UPDATE engine.task SET run_at = now()").update();
        ClaimedTask theirs = db.tasks.claim("w2", 1, Duration.ofMinutes(1)).getFirst();

        assertThat(theirs.id()).isEqualTo(mine.id());
        assertThat(theirs.leaseToken()).isEqualTo(mine.leaseToken() + 1);
        assertThat(db.tasks.holdsLease(mine.id(), mine.leaseToken())).isFalse();
        assertThat(db.tasks.rescheduleFenced(mine.id(), mine.leaseToken(), Duration.ofSeconds(1))).isFalse();
        assertThat(db.tasks.deleteFenced(mine.id(), mine.leaseToken())).isFalse();
        assertThat(db.tasks.deleteFenced(theirs.id(), theirs.leaseToken())).isTrue();
    }

    private UUID insertDueTask(String partitionKey) {
        UUID workflowId = UUID.randomUUID();
        db.transaction.executeWithoutResult(status -> {
            db.workflows.insertIfAbsent(workflowId, "t", workflowId.toString(), partitionKey, "{}");
            db.tasks.insert(workflowId, 0, TaskKind.EXECUTE, partitionKey);
        });
        return workflowId;
    }
}

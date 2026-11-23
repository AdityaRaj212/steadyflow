package dev.adityaraj.steadyflow.chaos.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Tests the tester. A checker that always says PASS would make every chaos scenario meaningless, so after a
 * healthy run this breaks the database one way at a time and expects the matching invariant to fail.
 */
class InvariantCheckerChaosIT {

    private static ChaosStack stack;
    private static Workload workload;
    private static InvariantChecker checker;

    @BeforeAll
    static void start() {
        stack = ChaosStack.start("checker", 1, Duration.ofSeconds(1), ChaosStack.chaosDefaults());
        workload = Workload.create(stack, 1, 2, "OK");
        workload.post(10);
        checker = new InvariantChecker(stack, workload.receiver());
    }

    @AfterAll
    static void stop() {
        if (stack != null) {
            stack.close();
        }
    }

    @Test
    void aHealthyRunPassesAndEachKindOfViolationIsCaught() throws Exception {
        InvariantChecker.Report healthy = checker.check("checker-healthy", workload.accepted(), Duration.ofSeconds(60), List.of());
        assertThat(healthy.passed()).as(healthy.render()).isTrue();

        // INV-1: the API accepted an event that isn't stored.
        Map<String, Integer> withLost = new HashMap<>(workload.accepted());
        withLost.put(UUID.randomUUID().toString(), 2);
        assertFails("INV-1", check("checker-lost-event", withLost));

        String workflow = single("SELECT workflow_id::text FROM webhook.delivery WHERE status = 'DELIVERED' LIMIT 1");
        String delivery = single("SELECT id::text FROM webhook.delivery WHERE workflow_id = '" + workflow + "'");

        // INV-1: a workflow that never finished.
        update("UPDATE engine.workflow_run SET status = 'RUNNING' WHERE id = '" + workflow + "'");
        assertFails("INV-1", check("checker-open-workflow", workload.accepted()));
        update("UPDATE engine.workflow_run SET status = 'COMPLETED' WHERE id = '" + workflow + "'");

        // INV-2: a second completed attempt, as an unfenced late write from a zombie would leave.
        String zombie = single("""
                INSERT INTO engine.step_attempt (workflow_id, step_index, attempt, worker_id, outcome, finished_at)
                SELECT workflow_id, step_index, attempt + 100, 'zombie', 'COMPLETED', now()
                FROM engine.step_attempt WHERE workflow_id = '%s' AND outcome = 'COMPLETED'
                RETURNING id::text
                """.formatted(workflow));
        assertFails("INV-2", check("checker-twice-completed", workload.accepted()));
        update("DELETE FROM engine.step_attempt WHERE id = " + zombie);

        // INV-2: a result recorded after a newer claim had started. Here the newer claim's attempt row is made
        // up, starting a second before the completed attempt finished: what a zombie's late write that landed
        // before the new owner's result leaves. Nothing else is wrong, so only the ordering check can see it.
        String newer = single("""
                INSERT INTO engine.step_attempt (workflow_id, step_index, attempt, worker_id, started_at)
                SELECT workflow_id, step_index, attempt + 100, 'new-owner', finished_at - interval '1 second'
                FROM engine.step_attempt WHERE workflow_id = '%s' AND outcome = 'COMPLETED'
                RETURNING id::text
                """.formatted(workflow));
        assertFails("INV-2", check("checker-late-write", workload.accepted()));
        update("DELETE FROM engine.step_attempt WHERE id = " + newer);

        // INV-2: a second successful attempt in the delivery log.
        String second = single("""
                INSERT INTO webhook.delivery_attempt (delivery_id, attempt_no, duration_ms, http_status)
                SELECT delivery_id, attempt_no + 100, 1, 200 FROM webhook.delivery_attempt
                WHERE delivery_id = '%s' AND http_status = 200
                RETURNING id::text
                """.formatted(delivery));
        assertFails("INV-2", check("checker-twice-succeeded", workload.accepted()));
        update("DELETE FROM webhook.delivery_attempt WHERE id = " + second);

        // INV-2: the delivery's status disagrees with its workflow.
        update("UPDATE webhook.delivery SET status = 'DEAD_LETTERED' WHERE id = '" + delivery + "'");
        assertFails("INV-2", check("checker-disagree", workload.accepted()));
        update("UPDATE webhook.delivery SET status = 'DELIVERED' WHERE id = '" + delivery + "'");

        InvariantChecker.Report restored = check("checker-restored", workload.accepted());
        assertThat(restored.passed()).as("every change above was undone: " + restored.render()).isTrue();

        // INV-3: the receiver got a request the delivery log has no row for. Last, because it isn't undone.
        update("DELETE FROM webhook.delivery_attempt WHERE delivery_id = '" + delivery + "'");
        assertFails("INV-3", check("checker-unlogged", workload.accepted()));
    }

    private static InvariantChecker.Report check(String name, Map<String, Integer> accepted) throws SQLException {
        return checker.check(name, accepted, Duration.ZERO, List.of());
    }

    private static void assertFails(String id, InvariantChecker.Report report) {
        assertThat(report.results()).filteredOn(r -> r.id().equals(id)).singleElement()
                .satisfies(r -> assertThat(r.passed()).as(report.render()).isFalse());
    }

    private static String single(String sql) throws SQLException {
        try (Connection db = stack.connect(); PreparedStatement query = db.prepareStatement(sql); ResultSet rs = query.executeQuery()) {
            assertThat(rs.next()).as(sql).isTrue();
            return rs.getString(1);
        }
    }

    private static void update(String sql) throws SQLException {
        try (Connection db = stack.connect(); PreparedStatement statement = db.prepareStatement(sql)) {
            assertThat(statement.executeUpdate()).as(sql).isPositive();
        }
    }
}

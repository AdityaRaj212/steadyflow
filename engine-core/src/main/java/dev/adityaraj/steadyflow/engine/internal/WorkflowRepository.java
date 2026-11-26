package dev.adityaraj.steadyflow.engine.internal;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import dev.adityaraj.steadyflow.engine.api.WorkflowStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

/** SQL for {@code engine.workflow_run}. */
public class WorkflowRepository {

    /** The columns a worker needs to run a step. */
    public record WorkflowRow(UUID id, String workflowType, String partitionKey, String input, WorkflowStatus status,
                              int currentStep) {
    }

    /** Everything about a run, for inspection. */
    public record WorkflowHeader(UUID id, String workflowType, String idempotencyKey, String partitionKey,
                                 WorkflowStatus status, int currentStep, OffsetDateTime createdAt) {
    }

    private final JdbcClient jdbc;

    public WorkflowRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts a run unless one with the same type and idempotency key exists. Returns true if this call
     * created it. {@code input} must be valid JSON text; PostgreSQL rejects anything else.
     */
    public boolean insertIfAbsent(UUID id, String workflowType, String idempotencyKey, String partitionKey, String input) {
        int rows = jdbc.sql("""
                INSERT INTO engine.workflow_run (id, workflow_type, idempotency_key, partition_key, input, status)
                VALUES (:id, :type, :key, :partitionKey, CAST(:input AS jsonb), :status)
                ON CONFLICT ON CONSTRAINT workflow_run_idempotent DO NOTHING
                """)
                .param("id", id)
                .param("type", workflowType)
                .param("key", idempotencyKey)
                .param("partitionKey", partitionKey)
                .param("input", input)
                .param("status", WorkflowStatus.RUNNING.name())
                .update();
        return rows == 1;
    }

    /**
     * The start of the current period of length {@code period}, by the database clock: periods are counted
     * from the Unix epoch, so every process computes the same boundaries.
     */
    public Instant periodStart(Duration period) {
        return jdbc.sql("SELECT to_timestamp(floor(extract(epoch FROM now()) / :seconds) * :seconds)")
                .param("seconds", period.toNanos() / 1_000_000_000.0)
                .query(OffsetDateTime.class)
                .single()
                .toInstant();
    }

    public UUID findId(String workflowType, String idempotencyKey) {
        return jdbc.sql("SELECT id FROM engine.workflow_run WHERE workflow_type = :type AND idempotency_key = :key")
                .param("type", workflowType)
                .param("key", idempotencyKey)
                .query(UUID.class)
                .single();
    }

    public Optional<WorkflowRow> find(UUID id) {
        return jdbc.sql("""
                SELECT id, workflow_type, partition_key, input::text AS input, status, current_step
                FROM   engine.workflow_run WHERE id = :id
                """)
                .param("id", id)
                .query((rs, rowNum) -> new WorkflowRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("workflow_type"),
                        rs.getString("partition_key"),
                        rs.getString("input"),
                        WorkflowStatus.valueOf(rs.getString("status")),
                        rs.getInt("current_step")))
                .optional();
    }

    public Optional<WorkflowHeader> findHeader(UUID id) {
        return jdbc.sql("""
                SELECT id, workflow_type, idempotency_key, partition_key, status, current_step, created_at
                FROM   engine.workflow_run WHERE id = :id
                """)
                .param("id", id)
                .query((rs, rowNum) -> new WorkflowHeader(
                        rs.getObject("id", UUID.class),
                        rs.getString("workflow_type"),
                        rs.getString("idempotency_key"),
                        rs.getString("partition_key"),
                        WorkflowStatus.valueOf(rs.getString("status")),
                        rs.getInt("current_step"),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .optional();
    }

    public void advance(UUID id, int currentStep) {
        jdbc.sql("UPDATE engine.workflow_run SET current_step = :step, updated_at = now() WHERE id = :id")
                .param("step", currentStep)
                .param("id", id)
                .update();
    }

    /** Moves the run from {@code from} to {@code to}. Returns false if it was not in {@code from}. */
    public boolean transition(UUID id, WorkflowStatus from, WorkflowStatus to) {
        return jdbc.sql("UPDATE engine.workflow_run SET status = :to, updated_at = now() WHERE id = :id AND status = :from")
                .param("to", to.name())
                .param("from", from.name())
                .param("id", id)
                .update() == 1;
    }

    /**
     * How many runs are in {@code status}. There is no index on status, so this scans the table; retention (M6)
     * keeps the table bounded, and the load baseline will show whether that is enough.
     */
    public long countByStatus(WorkflowStatus status) {
        return jdbc.sql("SELECT count(*) FROM engine.workflow_run WHERE status = :status")
                .param("status", status.name())
                .query(Long.class)
                .single();
    }

    public void setStatus(UUID id, WorkflowStatus status) {
        jdbc.sql("UPDATE engine.workflow_run SET status = :status, updated_at = now() WHERE id = :id")
                .param("status", status.name())
                .param("id", id)
                .update();
    }
}

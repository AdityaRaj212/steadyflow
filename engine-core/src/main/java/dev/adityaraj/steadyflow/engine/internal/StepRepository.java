package dev.adityaraj.steadyflow.engine.internal;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import dev.adityaraj.steadyflow.engine.api.StepStatus;
import dev.adityaraj.steadyflow.engine.api.TaskKind;
import org.springframework.jdbc.core.simple.JdbcClient;

/** SQL for {@code engine.step_run} (per-step state) and {@code engine.step_attempt} (per-claim history). */
public class StepRepository {

    public record StepRow(int stepIndex, StepStatus status, Optional<String> output, Optional<String> lastError) {
    }

    public record AttemptRow(int stepIndex, TaskKind kind, int attempt, String workerId, Optional<String> outcome,
                             Optional<String> error, OffsetDateTime startedAt, Optional<OffsetDateTime> finishedAt) {
    }

    private final JdbcClient jdbc;

    public StepRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insertPending(UUID workflowId, int stepIndex) {
        jdbc.sql("INSERT INTO engine.step_run (workflow_id, step_index, status) VALUES (:workflowId, :stepIndex, :status)")
                .param("workflowId", workflowId)
                .param("stepIndex", stepIndex)
                .param("status", StepStatus.PENDING.name())
                .update();
    }

    public void setStatus(UUID workflowId, int stepIndex, StepStatus status) {
        jdbc.sql("UPDATE engine.step_run SET status = :status WHERE workflow_id = :workflowId AND step_index = :stepIndex")
                .param("status", status.name())
                .param("workflowId", workflowId)
                .param("stepIndex", stepIndex)
                .update();
    }

    public void complete(UUID workflowId, int stepIndex, String output) {
        jdbc.sql("""
                UPDATE engine.step_run
                SET    status = :status, output = CAST(:output AS jsonb), last_error = NULL
                WHERE  workflow_id = :workflowId AND step_index = :stepIndex
                """)
                .param("status", StepStatus.COMPLETED.name())
                .param("output", output)
                .param("workflowId", workflowId)
                .param("stepIndex", stepIndex)
                .update();
    }

    /** The step's compensation completed (ADR 0032). Clears the error a retried compensation left. */
    public void compensated(UUID workflowId, int stepIndex) {
        jdbc.sql("""
                UPDATE engine.step_run SET status = :status, last_error = NULL
                WHERE  workflow_id = :workflowId AND step_index = :stepIndex
                """)
                .param("status", StepStatus.COMPENSATED.name())
                .param("workflowId", workflowId)
                .param("stepIndex", stepIndex)
                .update();
    }

    public Optional<StepStatus> status(UUID workflowId, int stepIndex) {
        return jdbc.sql("SELECT status FROM engine.step_run WHERE workflow_id = :workflowId AND step_index = :stepIndex")
                .param("workflowId", workflowId)
                .param("stepIndex", stepIndex)
                .query((rs, rowNum) -> StepStatus.valueOf(rs.getString("status")))
                .optional();
    }

    public void recordError(UUID workflowId, int stepIndex, StepStatus status, String error) {
        jdbc.sql("""
                UPDATE engine.step_run
                SET    status = :status, last_error = :error
                WHERE  workflow_id = :workflowId AND step_index = :stepIndex
                """)
                .param("status", status.name())
                .param("error", error)
                .param("workflowId", workflowId)
                .param("stepIndex", stepIndex)
                .update();
    }

    /** Outputs of the steps before {@code stepIndex}, in step order, with empty for steps that recorded none. */
    public List<Optional<String>> outputsBefore(UUID workflowId, int stepIndex) {
        return jdbc.sql("""
                SELECT output::text AS output
                FROM   engine.step_run
                WHERE  workflow_id = :workflowId AND step_index < :stepIndex
                ORDER  BY step_index
                """)
                .param("workflowId", workflowId)
                .param("stepIndex", stepIndex)
                .query((rs, rowNum) -> Optional.ofNullable(rs.getString("output")))
                .list();
    }

    public List<StepRow> steps(UUID workflowId) {
        return jdbc.sql("""
                SELECT step_index, status, output::text AS output, last_error
                FROM   engine.step_run WHERE workflow_id = :workflowId ORDER BY step_index
                """)
                .param("workflowId", workflowId)
                .query((rs, rowNum) -> new StepRow(
                        rs.getInt("step_index"),
                        StepStatus.valueOf(rs.getString("status")),
                        Optional.ofNullable(rs.getString("output")),
                        Optional.ofNullable(rs.getString("last_error"))))
                .list();
    }

    public void startAttempt(UUID workflowId, int stepIndex, TaskKind kind, int attempt, String workerId) {
        jdbc.sql("""
                INSERT INTO engine.step_attempt (workflow_id, step_index, kind, attempt, worker_id)
                VALUES (:workflowId, :stepIndex, :kind, :attempt, :workerId)
                """)
                .param("workflowId", workflowId)
                .param("stepIndex", stepIndex)
                .param("kind", kind.name())
                .param("attempt", attempt)
                .param("workerId", workerId)
                .update();
    }

    public void finishAttempt(UUID workflowId, int stepIndex, TaskKind kind, int attempt, String outcome, String error) {
        jdbc.sql("""
                UPDATE engine.step_attempt
                SET    outcome = :outcome, error = :error, finished_at = now()
                WHERE  workflow_id = :workflowId AND step_index = :stepIndex AND kind = :kind AND attempt = :attempt
                """)
                .param("outcome", outcome)
                .param("error", error)
                .param("workflowId", workflowId)
                .param("stepIndex", stepIndex)
                .param("kind", kind.name())
                .param("attempt", attempt)
                .update();
    }

    /** Removes this claim's attempt row: used when the attempt is given back uncounted (Defer, shutdown). */
    public void deleteAttempt(UUID workflowId, int stepIndex, TaskKind kind, int attempt) {
        jdbc.sql("""
                DELETE FROM engine.step_attempt
                WHERE  workflow_id = :workflowId AND step_index = :stepIndex AND kind = :kind AND attempt = :attempt
                """)
                .param("workflowId", workflowId)
                .param("stepIndex", stepIndex)
                .param("kind", kind.name())
                .param("attempt", attempt)
                .update();
    }

    /** The highest attempt number of this kind recorded for a step, or 0 if none ran. */
    public int lastAttempt(UUID workflowId, int stepIndex, TaskKind kind) {
        return jdbc.sql("""
                SELECT COALESCE(max(attempt), 0) FROM engine.step_attempt
                WHERE  workflow_id = :workflowId AND step_index = :stepIndex AND kind = :kind
                """)
                .param("workflowId", workflowId)
                .param("stepIndex", stepIndex)
                .param("kind", kind.name())
                .query(Integer.class)
                .single();
    }

    public List<AttemptRow> attempts(UUID workflowId) {
        return jdbc.sql("""
                SELECT step_index, kind, attempt, worker_id, outcome, error, started_at, finished_at
                FROM   engine.step_attempt WHERE workflow_id = :workflowId ORDER BY step_index, id
                """)
                .param("workflowId", workflowId)
                .query((rs, rowNum) -> new AttemptRow(
                        rs.getInt("step_index"),
                        TaskKind.valueOf(rs.getString("kind")),
                        rs.getInt("attempt"),
                        rs.getString("worker_id"),
                        Optional.ofNullable(rs.getString("outcome")),
                        Optional.ofNullable(rs.getString("error")),
                        rs.getObject("started_at", OffsetDateTime.class),
                        Optional.ofNullable(rs.getObject("finished_at", OffsetDateTime.class))))
                .list();
    }
}

package dev.adityaraj.steadyflow.engine.internal;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;

/** SQL for the {@code engine.task} queue table (ADR 0004). All times come from the database clock. */
public class TaskRepository {

    private final JdbcClient jdbc;

    public TaskRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Schedules a step. The caller's transaction must be open. */
    public void insert(UUID workflowId, int stepIndex, TaskKind kind, String partitionKey) {
        jdbc.sql("""
                INSERT INTO engine.task (workflow_id, step_index, kind, partition_key, run_at)
                VALUES (:workflowId, :stepIndex, :kind, :partitionKey, now())
                """)
                .param("workflowId", workflowId)
                .param("stepIndex", stepIndex)
                .param("kind", kind.name())
                .param("partitionKey", partitionKey)
                .update();
    }

    /**
     * Claims up to {@code limit} due tasks for {@code workerId}, oldest first, in one statement.
     *
     * <p>{@code FOR UPDATE SKIP LOCKED} makes concurrent claimers skip each other's rows instead of
     * waiting or double-claiming. The lease is {@code run_at} moved into the future; the fencing token
     * {@code lease_token} is incremented; and the claim counts as an attempt.
     */
    public List<ClaimedTask> claim(String workerId, int limit, Duration lease) {
        if (limit <= 0) {
            return List.of();
        }
        return jdbc.sql("""
                UPDATE engine.task t
                SET    lease_token = t.lease_token + 1,
                       lease_owner = :workerId,
                       run_at      = now() + make_interval(secs => :leaseSeconds),
                       attempt     = t.attempt + 1
                FROM  (SELECT id
                       FROM   engine.task
                       WHERE  run_at <= now()
                       ORDER  BY run_at
                       LIMIT  :limit
                       FOR UPDATE SKIP LOCKED) due
                WHERE  t.id = due.id
                RETURNING t.id, t.workflow_id, t.step_index, t.kind, t.partition_key, t.attempt, t.lease_token
                """)
                .param("workerId", workerId)
                .param("leaseSeconds", seconds(lease))
                .param("limit", limit)
                .query((rs, rowNum) -> new ClaimedTask(
                        rs.getLong("id"),
                        rs.getObject("workflow_id", UUID.class),
                        rs.getInt("step_index"),
                        TaskKind.valueOf(rs.getString("kind")),
                        rs.getString("partition_key"),
                        rs.getInt("attempt"),
                        rs.getLong("lease_token")))
                .list();
    }

    /** Removes a finished task. Returns false if the lease was lost (the token no longer matches). */
    public boolean deleteFenced(long id, long leaseToken) {
        int rows = jdbc.sql("DELETE FROM engine.task WHERE id = :id AND lease_token = :token")
                .param("id", id)
                .param("token", leaseToken)
                .update();
        return rows == 1;
    }

    /** Makes a task due again after {@code delay}. Returns false if the lease was lost. */
    public boolean rescheduleFenced(long id, long leaseToken, Duration delay) {
        int rows = jdbc.sql("""
                UPDATE engine.task
                SET    run_at = now() + make_interval(secs => :delaySeconds), lease_owner = NULL
                WHERE  id = :id AND lease_token = :token
                """)
                .param("delaySeconds", seconds(delay))
                .param("id", id)
                .param("token", leaseToken)
                .update();
        return rows == 1;
    }

    /** True while the lease is still this worker's. Used to fence writes to other tables. */
    public boolean holdsLease(long id, long leaseToken) {
        return jdbc.sql("SELECT count(*) FROM engine.task WHERE id = :id AND lease_token = :token")
                .param("id", id)
                .param("token", leaseToken)
                .query(Long.class)
                .single() == 1;
    }

    /** Durations travel to SQL as fractional seconds and become an interval there, so no driver-specific type is needed. */
    private static double seconds(Duration duration) {
        return duration.toNanos() / 1_000_000_000.0;
    }
}

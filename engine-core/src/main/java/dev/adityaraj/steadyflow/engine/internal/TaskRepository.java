package dev.adityaraj.steadyflow.engine.internal;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.support.AbstractSqlTypeValue;

/**
 * SQL for the {@code engine.task} queue table (ADR 0004). All lease times come from the database clock.
 *
 * <p>Every write that ends this worker's ownership of a task (finish, retry, defer, release) either deletes
 * the row or increments {@code lease_token}. So once a result has been recorded, repeating the same
 * recording transaction fails the fence. That makes it safe to retry a recording whose commit
 * acknowledgement was lost.
 */
public class TaskRepository {

    private final JdbcClient jdbc;

    public TaskRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Schedules a step, due at once. The caller's transaction must be open. */
    public void insert(UUID workflowId, int stepIndex, TaskKind kind, String partitionKey) {
        insert(workflowId, stepIndex, kind, partitionKey, Duration.ZERO);
    }

    /**
     * Schedules a step, due {@code delay} from now by the database clock (F-11, ADR 0006): a delayed step is an
     * ordinary task whose {@code run_at} is in the future, so the claim query needs no change. The caller's
     * transaction must be open.
     */
    public void insert(UUID workflowId, int stepIndex, TaskKind kind, String partitionKey, Duration delay) {
        insertAt(workflowId, stepIndex, kind, partitionKey, delay, 0);
    }

    /**
     * Schedules a step that already made {@code lastAttempt} attempts. The next claim is attempt
     * {@code lastAttempt + 1}, and the retry limit counts from there (design.md section 5.4).
     */
    public void insertRequeued(UUID workflowId, int stepIndex, TaskKind kind, String partitionKey, int lastAttempt) {
        insertAt(workflowId, stepIndex, kind, partitionKey, Duration.ZERO, lastAttempt);
    }

    private void insertAt(UUID workflowId, int stepIndex, TaskKind kind, String partitionKey, Duration delay,
                          int lastAttempt) {
        jdbc.sql("""
                INSERT INTO engine.task (workflow_id, step_index, kind, partition_key, run_at, attempt, requeued_at_attempt)
                VALUES (:workflowId, :stepIndex, :kind, :partitionKey, now() + make_interval(secs => :delaySeconds),
                        :attempt, :attempt)
                """)
                .param("workflowId", workflowId)
                .param("stepIndex", stepIndex)
                .param("kind", kind.name())
                .param("partitionKey", partitionKey)
                .param("delaySeconds", seconds(delay))
                .param("attempt", lastAttempt)
                .update();
    }

    /**
     * Claims up to {@code limit} due tasks for {@code workerId}, oldest first, in one statement.
     *
     * <p>{@code FOR UPDATE SKIP LOCKED} makes concurrent claimers skip each other's rows instead of
     * waiting or double-claiming. The lease is {@code run_at} moved into the future; the fencing token
     * {@code lease_token} is incremented; and the claim counts as an attempt.
     *
     * <p>RETURNING reads {@code due.*} for the row as it was before this update: how long it had been due, and
     * whether it still had an owner. Every write that gives a task back clears {@code lease_owner}, so an owner
     * still set means that owner's lease ran out (metrics, ADR 0026).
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
                FROM  (SELECT id, run_at, lease_owner
                       FROM   engine.task
                       WHERE  run_at <= now()
                       ORDER  BY run_at
                       LIMIT  :limit
                       FOR UPDATE SKIP LOCKED) due
                WHERE  t.id = due.id
                RETURNING t.id, t.workflow_id, t.step_index, t.kind, t.partition_key, t.attempt, t.lease_token,
                          t.requeued_at_attempt,
                          extract(epoch FROM now() - due.run_at) AS overdue_seconds,
                          due.lease_owner IS NOT NULL AS took_over_lease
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
                        rs.getLong("lease_token"),
                        rs.getInt("requeued_at_attempt"),
                        Duration.ofNanos(Math.round(rs.getDouble("overdue_seconds") * 1_000_000_000)),
                        rs.getBoolean("took_over_lease")))
                .list();
    }

    /**
     * How long the most overdue unclaimed task has been due, or zero if none is. A leased task's
     * {@code run_at} is its lease expiry, in the future, so tasks in flight don't count until their lease runs out.
     */
    public Duration oldestDueAge() {
        double seconds = jdbc.sql("""
                SELECT coalesce(extract(epoch FROM now() - min(run_at)), 0) FROM engine.task WHERE run_at <= now()
                """)
                .query(Double.class)
                .single();
        return Duration.ofNanos(Math.round(seconds * 1_000_000_000));
    }

    /**
     * Heartbeat: extends every lease in {@code tokensById} whose token still matches, in one statement
     * (ADR 0004). Returns the ids that were extended; any other id's lease was lost.
     */
    public Set<Long> extendLeases(Map<Long, Long> tokensById, Duration lease) {
        if (tokensById.isEmpty()) {
            return Set.of();
        }
        Long[] ids = new Long[tokensById.size()];
        Long[] tokens = new Long[tokensById.size()];
        int i = 0;
        for (Map.Entry<Long, Long> entry : tokensById.entrySet()) {
            ids[i] = entry.getKey();
            tokens[i] = entry.getValue();
            i++;
        }
        List<Long> extended = jdbc.sql("""
                UPDATE engine.task t
                SET    run_at = now() + make_interval(secs => :leaseSeconds)
                FROM   unnest(:ids, :tokens) AS held(id, token)
                WHERE  t.id = held.id AND t.lease_token = held.token
                RETURNING t.id
                """)
                .param("leaseSeconds", seconds(lease))
                .param("ids", bigintArray(ids))
                .param("tokens", bigintArray(tokens))
                .query(Long.class)
                .list();
        return new HashSet<>(extended);
    }

    /** Removes a finished task. Returns false if the lease was lost (the token no longer matches). */
    public boolean deleteFenced(long id, long leaseToken) {
        int rows = jdbc.sql("DELETE FROM engine.task WHERE id = :id AND lease_token = :token")
                .param("id", id)
                .param("token", leaseToken)
                .update();
        return rows == 1;
    }

    /** Makes a task due again after {@code delay}, counting the attempt. Returns false if the lease was lost. */
    public boolean rescheduleFenced(long id, long leaseToken, Duration delay) {
        int rows = jdbc.sql("""
                UPDATE engine.task
                SET    run_at = now() + make_interval(secs => :delaySeconds), lease_owner = NULL,
                       lease_token = lease_token + 1
                WHERE  id = :id AND lease_token = :token
                """)
                .param("delaySeconds", seconds(delay))
                .param("id", id)
                .param("token", leaseToken)
                .update();
        return rows == 1;
    }

    /**
     * Gives a task back without counting the attempt: due at {@code runAt}, or at once if null. Used by
     * Defer and by a worker returning unfinished work on shutdown. Returns false if the lease was lost.
     */
    public boolean returnUncountedFenced(long id, long leaseToken, Instant runAt) {
        int rows = jdbc.sql("""
                UPDATE engine.task
                SET    run_at = COALESCE(CAST(:runAt AS timestamptz), now()), attempt = attempt - 1,
                       lease_owner = NULL, lease_token = lease_token + 1
                WHERE  id = :id AND lease_token = :token
                """)
                .param("runAt", runAt == null ? null : OffsetDateTime.ofInstant(runAt, ZoneOffset.UTC))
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

    private static AbstractSqlTypeValue bigintArray(Long[] values) {
        // Named-parameter expansion would turn a collection into an IN list, so build a real SQL array.
        return new AbstractSqlTypeValue() {
            @Override
            protected Object createTypeValue(Connection connection, int sqlType, String typeName) throws SQLException {
                return connection.createArrayOf("bigint", values);
            }
        };
    }
}

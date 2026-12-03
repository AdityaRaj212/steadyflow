package dev.adityaraj.steadyflow.engine.internal;

import java.time.Duration;

import org.springframework.jdbc.core.simple.JdbcClient;

/** SQL for deleting finished engine history (F-23, ADR 0016). */
public class HistoryRepository {

    /** Rows one batch deleted, per table. */
    public record Deleted(long runs, long steps, long attempts) {
    }

    private final JdbcClient jdbc;

    public HistoryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Deletes up to {@code limit} runs that finished longer ago than their window, with their steps and attempts,
     * in one statement. A compensated run is finished and can't be requeued, so it has the completed window
     * (ADR 0032). {@code updated_at} is set by the statement that makes a run terminal, so it is the time
     * the run finished.
     *
     * <p>{@code FOR UPDATE SKIP LOCKED} makes this safe next to a requeue: a run being requeued is locked and
     * skipped, and a run already requeued is RUNNING again, which the lock's re-check of the WHERE clause sees.
     * The children are deleted in the same statement as their run; PostgreSQL checks the foreign keys at the end
     * of the statement, after all three deletes. A terminal run has no task (the task is deleted when the run
     * finishes), so the task table is never touched.
     */
    public Deleted deleteFinished(Duration completed, Duration deadLettered, int limit) {
        return jdbc.sql("""
                WITH doomed AS (
                    SELECT id FROM engine.workflow_run
                    WHERE  (status IN ('COMPLETED', 'COMPENSATED') AND updated_at < now() - make_interval(secs => :completed))
                       OR  (status = 'DEAD_LETTERED' AND updated_at < now() - make_interval(secs => :deadLettered))
                    LIMIT  :limit
                    FOR UPDATE SKIP LOCKED
                ), attempts AS (
                    DELETE FROM engine.step_attempt WHERE workflow_id IN (SELECT id FROM doomed) RETURNING 1
                ), steps AS (
                    DELETE FROM engine.step_run WHERE workflow_id IN (SELECT id FROM doomed) RETURNING 1
                ), runs AS (
                    DELETE FROM engine.workflow_run WHERE id IN (SELECT id FROM doomed) RETURNING 1
                )
                SELECT (SELECT count(*) FROM runs) AS runs, (SELECT count(*) FROM steps) AS steps,
                       (SELECT count(*) FROM attempts) AS attempts
                """)
                .param("completed", seconds(completed))
                .param("deadLettered", seconds(deadLettered))
                .param("limit", limit)
                .query((rs, n) -> new Deleted(rs.getLong("runs"), rs.getLong("steps"), rs.getLong("attempts")))
                .single();
    }

    private static double seconds(Duration duration) {
        return duration.toNanos() / 1_000_000_000.0;
    }
}

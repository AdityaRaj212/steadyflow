package dev.adityaraj.steadyflow.webhook.delivery;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for {@code webhook.range_replay} (ADR 0029), and the query that picks each batch's deliveries. */
@Repository
public class RangeReplayRepository {

    public enum State { RUNNING, COMPLETED, FAILED }

    /** A range replay as the tenant sees it. {@code to} is as requested; batches also stop at {@code createdAt}. */
    public record RangeReplayRow(UUID id, UUID endpointId, DeliveryStatus status, Instant from, Instant to,
                                 State state, int replayed, int skipped, Instant createdAt, Instant finishedAt) {
    }

    /**
     * A range replay as a batch sees it, once locked.
     *
     * @param cursorCreatedAt with {@code cursorId}, the last original handled, or null before the first batch
     * @param dbNow           the database clock in the batch's transaction, for the pause (design.md section 2)
     */
    record Job(UUID id, UUID tenantId, UUID endpointId, DeliveryStatus status, Instant from, Instant to,
               Instant createdAt, Instant cursorCreatedAt, UUID cursorId, Instant dbNow) {

        /** Where this batch starts: the window's start, or the cursor once there is one. */
        Instant start() {
            return cursorCreatedAt == null || from.isAfter(cursorCreatedAt) ? from : cursorCreatedAt;
        }

        /** Where the window ends: as requested, but never later than the request itself. */
        Instant end() {
            return to.isBefore(createdAt) ? to : createdAt;
        }
    }

    /**
     * An original delivery in the window, and the latest delivery of the same event to the same endpoint: the
     * original itself, or its most recent replay. The latest is what gets replayed.
     */
    record Candidate(UUID originalId, Instant originalCreatedAt, UUID latestId, UUID eventId, Instant latestCreatedAt) {
    }

    private static final String COLUMNS = "id, endpoint_id, delivery_status, from_time, to_time, state, replayed, "
            + "skipped, created_at, finished_at";

    private final JdbcClient jdbc;

    public RangeReplayRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Whether the tenant's endpoint is enabled; empty if it is unknown, deleted or another tenant's. */
    Optional<Boolean> endpointEnabled(UUID tenantId, UUID endpointId) {
        return jdbc.sql("SELECT enabled FROM webhook.endpoint WHERE id = :id AND tenant_id = :tenantId AND deleted_at IS NULL")
                .param("id", endpointId)
                .param("tenantId", tenantId)
                .query(Boolean.class)
                .optional();
    }

    /**
     * Inserts a RUNNING range replay unless the tenant already used {@code idempotencyKey} on this endpoint. Returns
     * false then. A concurrent insert with the same key waits for the first to commit, then inserts nothing.
     */
    boolean insert(UUID id, UUID tenantId, UUID endpointId, String idempotencyKey, DeliveryStatus status,
                   Instant from, Instant to) {
        return jdbc.sql("""
                INSERT INTO webhook.range_replay (id, tenant_id, endpoint_id, idempotency_key, delivery_status,
                                                  from_time, to_time)
                VALUES (:id, :tenantId, :endpointId, :key, :status, :from, :to)
                ON CONFLICT ON CONSTRAINT range_replay_idempotent DO NOTHING
                """)
                .param("id", id)
                .param("tenantId", tenantId)
                .param("endpointId", endpointId)
                .param("key", idempotencyKey)
                .param("status", status.name())
                .param("from", timestamp(from), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("to", timestamp(to), Types.TIMESTAMP_WITH_TIMEZONE)
                .update() == 1;
    }

    void setWorkflow(UUID id, UUID workflowId) {
        jdbc.sql("UPDATE webhook.range_replay SET workflow_id = :workflowId WHERE id = :id")
                .param("id", id)
                .param("workflowId", workflowId)
                .update();
    }

    Optional<RangeReplayRow> findByKey(UUID tenantId, UUID endpointId, String idempotencyKey) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM webhook.range_replay "
                        + "WHERE tenant_id = :tenantId AND endpoint_id = :endpointId AND idempotency_key = :key")
                .param("tenantId", tenantId)
                .param("endpointId", endpointId)
                .param("key", idempotencyKey)
                .query(RangeReplayRepository::row)
                .optional();
    }

    public Optional<RangeReplayRow> find(UUID tenantId, UUID endpointId, UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM webhook.range_replay "
                        + "WHERE id = :id AND tenant_id = :tenantId AND endpoint_id = :endpointId")
                .param("id", id)
                .param("tenantId", tenantId)
                .param("endpointId", endpointId)
                .query(RangeReplayRepository::row)
                .optional();
    }

    /**
     * Locks the range replay {@code FOR UPDATE}, so two executions of the same batch step take turns and the
     * second starts from the first's committed cursor. Empty if the row is gone.
     */
    Optional<Job> lock(UUID id) {
        return jdbc.sql("""
                SELECT id, tenant_id, endpoint_id, delivery_status, from_time, to_time, created_at,
                       cursor_created_at, cursor_id, now() AS db_now
                FROM   webhook.range_replay
                WHERE  id = :id
                FOR UPDATE
                """)
                .param("id", id)
                .query((rs, rowNum) -> new Job(
                        rs.getObject("id", UUID.class),
                        rs.getObject("tenant_id", UUID.class),
                        rs.getObject("endpoint_id", UUID.class),
                        DeliveryStatus.valueOf(rs.getString("delivery_status")),
                        instant(rs, "from_time"),
                        instant(rs, "to_time"),
                        instant(rs, "created_at"),
                        instant(rs, "cursor_created_at"),
                        rs.getObject("cursor_id", UUID.class),
                        instant(rs, "db_now")))
                .optional();
    }

    /**
     * The next originals after the cursor, oldest first, whose latest delivery to the endpoint has the job's
     * status. Takes no locks: each one is locked and checked again before it is replayed.
     *
     * <p>{@code created_at >= start} repeats the cursor's bound in a form the {@code (tenant_id, endpoint_id,
     * created_at)} index can start its scan from. The row comparison then drops what is at or before the cursor.
     */
    List<Candidate> candidates(Job job, int limit) {
        return jdbc.sql("""
                SELECT o.id AS original_id, o.created_at AS original_created_at,
                       l.id AS latest_id, l.event_id, l.created_at AS latest_created_at
                FROM   webhook.delivery o
                CROSS JOIN LATERAL (
                       SELECT id, event_id, status, created_at
                       FROM   webhook.delivery
                       WHERE  event_id = o.event_id AND endpoint_id = o.endpoint_id
                       ORDER BY created_at DESC, id DESC
                       LIMIT 1) l
                WHERE  o.tenant_id = :tenantId AND o.endpoint_id = :endpointId AND o.replay_of IS NULL
                AND    o.created_at >= :start AND o.created_at < :end
                AND    (CAST(:cursorId AS uuid) IS NULL
                        OR (o.created_at, o.id) > (CAST(:cursorAt AS timestamptz), CAST(:cursorId AS uuid)))
                AND    l.status = :status
                ORDER BY o.created_at, o.id
                LIMIT  :limit
                """)
                .param("tenantId", job.tenantId())
                .param("endpointId", job.endpointId())
                .param("start", timestamp(job.start()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("end", timestamp(job.end()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("cursorAt", timestamp(job.cursorCreatedAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("cursorId", job.cursorId(), Types.OTHER)
                .param("status", job.status().name())
                .param("limit", limit)
                .query((rs, rowNum) -> new Candidate(
                        rs.getObject("original_id", UUID.class),
                        instant(rs, "original_created_at"),
                        rs.getObject("latest_id", UUID.class),
                        rs.getObject("event_id", UUID.class),
                        instant(rs, "latest_created_at")))
                .list();
    }

    /**
     * Whether the candidate's latest delivery is still the latest of its event and endpoint. Read after locking
     * it, so a replay of it that committed meanwhile, by another range replay or a single one, is seen.
     */
    boolean isStillLatest(Candidate candidate, UUID endpointId) {
        return jdbc.sql("""
                SELECT NOT EXISTS (
                       SELECT 1 FROM webhook.delivery
                       WHERE  event_id = :eventId AND endpoint_id = :endpointId
                       AND    (created_at, id) > (:createdAt, :id))
                """)
                .param("eventId", candidate.eventId())
                .param("endpointId", endpointId)
                .param("createdAt", timestamp(candidate.latestCreatedAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("id", candidate.latestId())
                .query(Boolean.class)
                .single();
    }

    /** Moves the cursor to {@code last} and adds this batch's counts, in the batch's own transaction. */
    void advance(UUID id, Candidate last, int replayed, int skipped) {
        jdbc.sql("""
                UPDATE webhook.range_replay
                SET    cursor_created_at = :cursorAt, cursor_id = :cursorId,
                       replayed = replayed + :replayed, skipped = skipped + :skipped
                WHERE  id = :id
                """)
                .param("id", id)
                .param("cursorAt", timestamp(last.originalCreatedAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("cursorId", last.originalId())
                .param("replayed", replayed)
                .param("skipped", skipped)
                .update();
    }

    void finish(UUID id, State state) {
        jdbc.sql("UPDATE webhook.range_replay SET state = :state, finished_at = now() WHERE id = :id")
                .param("id", id)
                .param("state", state.name())
                .update();
    }

    private static OffsetDateTime timestamp(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static RangeReplayRow row(ResultSet rs, int rowNum) throws SQLException {
        return new RangeReplayRow(
                rs.getObject("id", UUID.class),
                rs.getObject("endpoint_id", UUID.class),
                DeliveryStatus.valueOf(rs.getString("delivery_status")),
                instant(rs, "from_time"),
                instant(rs, "to_time"),
                State.valueOf(rs.getString("state")),
                rs.getInt("replayed"),
                rs.getInt("skipped"),
                instant(rs, "created_at"),
                instant(rs, "finished_at"));
    }
}

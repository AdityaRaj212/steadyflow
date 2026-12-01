package dev.adityaraj.steadyflow.webhook.delivery;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for {@code webhook.delivery} and {@code webhook.delivery_attempt}. */
@Repository
public class DeliveryRepository {

    /** @param replayOf the delivery this one replays (ADR 0028), or null for an original */
    public record DeliveryRow(UUID id, UUID eventId, UUID endpointId, DeliveryStatus status, UUID replayOf,
                              Instant createdAt, Instant updatedAt) {
    }

    /** A delivery as a replay sees it once it holds the locks (ADR 0028). */
    record ReplaySource(UUID id, UUID eventId, UUID endpointId, DeliveryStatus status, boolean endpointEnabled,
                        boolean endpointDeleted) {
    }

    public record AttemptRow(int attemptNo, Instant startedAt, Integer durationMs, Integer httpStatus, String error,
                             String responseSnippet) {
    }

    /**
     * Everything the delivery step needs, loaded in one read.
     *
     * @param heldFrom when the delivery was created or last requeued: where its max-age starts (ADR 0024)
     * @param dbNow    the database clock at this read, the same clock as {@code heldFrom} and as the engine's
     *                 claim query, so deferral times don't depend on this worker's clock (INV-6)
     */
    record Target(UUID deliveryId, UUID tenantId, UUID eventId, UUID endpointId, String url, boolean endpointEnabled,
                  boolean endpointDeleted, byte[] payload, Instant heldFrom, Instant dbNow) {
    }

    /** Optional filters for {@link #search}; null means "any". */
    public record Filter(UUID endpointId, DeliveryStatus status, Instant from, Instant to, int limit) {
    }

    private static final String COLUMNS = "id, event_id, endpoint_id, status, replay_of, created_at, updated_at";

    private final JdbcClient jdbc;

    public DeliveryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID id, UUID eventId, UUID endpointId, UUID tenantId, UUID workflowId) {
        insert(id, eventId, endpointId, tenantId, workflowId, null);
    }

    /** A new PENDING delivery; {@code replayOf} is the delivery it replays, or null. */
    void insert(UUID id, UUID eventId, UUID endpointId, UUID tenantId, UUID workflowId, UUID replayOf) {
        jdbc.sql("""
                INSERT INTO webhook.delivery (id, event_id, endpoint_id, tenant_id, workflow_id, status, replay_of)
                VALUES (:id, :eventId, :endpointId, :tenantId, :workflowId, 'PENDING', :replayOf)
                """)
                .param("id", id)
                .param("eventId", eventId)
                .param("endpointId", endpointId)
                .param("tenantId", tenantId)
                .param("workflowId", workflowId)
                .param("replayOf", replayOf, java.sql.Types.OTHER)
                .update();
    }

    /** The event behind a tenant's delivery, if the delivery is theirs. Takes no lock. */
    Optional<UUID> eventId(UUID tenantId, UUID deliveryId) {
        return jdbc.sql("SELECT event_id FROM webhook.delivery WHERE id = :id AND tenant_id = :tenantId")
                .param("id", deliveryId)
                .param("tenantId", tenantId)
                .query(UUID.class)
                .optional();
    }

    /**
     * Locks the event against deletion, {@code FOR KEY SHARE}: waits while retention holds it, and keeps retention
     * from taking it until this transaction ends (its {@code FOR UPDATE SKIP LOCKED} passes over it). Returns false
     * if the event is gone. Lock the event before its deliveries, the order retention uses, so the two can't deadlock.
     */
    boolean lockEvent(UUID eventId) {
        return jdbc.sql("SELECT id FROM webhook.event WHERE id = :id FOR KEY SHARE")
                .param("id", eventId)
                .query(UUID.class)
                .optional()
                .isPresent();
    }

    /**
     * Locks the delivery {@code FOR UPDATE} and reads it with its endpoint's state. Waits for a requeue in progress,
     * so the status read is the committed one.
     */
    Optional<ReplaySource> lockForReplay(UUID deliveryId) {
        return jdbc.sql("""
                SELECT d.id, d.event_id, d.endpoint_id, d.status, e.enabled, e.deleted_at IS NOT NULL AS deleted
                FROM   webhook.delivery d
                JOIN   webhook.endpoint e ON e.id = d.endpoint_id
                WHERE  d.id = :id
                FOR UPDATE OF d
                """)
                .param("id", deliveryId)
                .query((rs, rowNum) -> new ReplaySource(
                        rs.getObject("id", UUID.class),
                        rs.getObject("event_id", UUID.class),
                        rs.getObject("endpoint_id", UUID.class),
                        DeliveryStatus.valueOf(rs.getString("status")),
                        rs.getBoolean("enabled"),
                        rs.getBoolean("deleted")))
                .optional();
    }

    /** The replay of {@code replayOf} that belongs to the engine run {@code workflowId}: a repeated replay request. */
    Optional<DeliveryRow> findReplay(UUID replayOf, UUID workflowId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM webhook.delivery WHERE replay_of = :replayOf AND workflow_id = :workflowId")
                .param("replayOf", replayOf)
                .param("workflowId", workflowId)
                .query(DeliveryRepository::row)
                .optional();
    }

    Optional<Target> loadTarget(UUID deliveryId) {
        return jdbc.sql("""
                SELECT d.id, d.tenant_id, d.event_id, d.endpoint_id, e.url, e.enabled,
                       e.deleted_at IS NOT NULL AS deleted, ev.payload,
                       COALESCE(d.requeued_at, d.created_at) AS held_from, now() AS db_now
                FROM   webhook.delivery d
                JOIN   webhook.endpoint e  ON e.id = d.endpoint_id
                JOIN   webhook.event    ev ON ev.id = d.event_id
                WHERE  d.id = :id
                """)
                .param("id", deliveryId)
                .query((rs, rowNum) -> new Target(
                        rs.getObject("id", UUID.class),
                        rs.getObject("tenant_id", UUID.class),
                        rs.getObject("event_id", UUID.class),
                        rs.getObject("endpoint_id", UUID.class),
                        rs.getString("url"),
                        rs.getBoolean("enabled"),
                        rs.getBoolean("deleted"),
                        rs.getBytes("payload"),
                        rs.getTimestamp("held_from").toInstant(),
                        rs.getTimestamp("db_now").toInstant()))
                .optional();
    }

    /** The engine run behind a tenant's delivery, if the delivery is theirs. */
    Optional<UUID> workflowId(UUID tenantId, UUID deliveryId) {
        return jdbc.sql("SELECT workflow_id FROM webhook.delivery WHERE id = :id AND tenant_id = :tenantId")
                .param("id", deliveryId)
                .param("tenantId", tenantId)
                .query(UUID.class)
                .optional();
    }

    void setStatus(UUID deliveryId, DeliveryStatus status) {
        jdbc.sql("UPDATE webhook.delivery SET status = :status, updated_at = now() WHERE id = :id")
                .param("id", deliveryId)
                .param("status", status.name())
                .update();
    }

    /**
     * Back to PENDING after a requeue, with a fresh max-age from now (ADR 0024). Returns false if the delivery
     * no longer exists: retention removed it meanwhile.
     */
    boolean markRequeued(UUID deliveryId) {
        return jdbc.sql("""
                UPDATE webhook.delivery SET status = 'PENDING', requeued_at = now(), updated_at = now() WHERE id = :id
                """)
                .param("id", deliveryId)
                .update() == 1;
    }

    /** Runs on its own (autocommit) before the HTTP call, so a crash mid-call still leaves a trace (S-8). */
    long startAttempt(UUID deliveryId, int attemptNo) {
        return jdbc.sql("""
                INSERT INTO webhook.delivery_attempt (delivery_id, attempt_no) VALUES (:deliveryId, :attemptNo)
                RETURNING id
                """)
                .param("deliveryId", deliveryId)
                .param("attemptNo", attemptNo)
                .query(Long.class)
                .single();
    }

    void finishAttempt(long attemptId, int durationMs, Integer httpStatus, String error, String responseSnippet) {
        jdbc.sql("""
                UPDATE webhook.delivery_attempt
                SET    duration_ms = :durationMs, http_status = :httpStatus, error = :error,
                       response_snippet = :snippet
                WHERE  id = :id
                """)
                .param("id", attemptId)
                .param("durationMs", durationMs)
                .param("httpStatus", httpStatus, java.sql.Types.INTEGER)
                .param("error", error, java.sql.Types.VARCHAR)
                .param("snippet", responseSnippet, java.sql.Types.VARCHAR)
                .update();
    }

    public Optional<DeliveryRow> find(UUID tenantId, UUID deliveryId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM webhook.delivery WHERE id = :id AND tenant_id = :tenantId")
                .param("id", deliveryId)
                .param("tenantId", tenantId)
                .query(DeliveryRepository::row)
                .optional();
    }

    public List<DeliveryRow> forEvent(UUID tenantId, UUID eventId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM webhook.delivery "
                        + "WHERE event_id = :eventId AND tenant_id = :tenantId ORDER BY created_at, id")
                .param("eventId", eventId)
                .param("tenantId", tenantId)
                .query(DeliveryRepository::row)
                .list();
    }

    public List<DeliveryRow> search(UUID tenantId, Filter filter) {
        // CAST gives PostgreSQL a type for parameters that may be null.
        return jdbc.sql("SELECT " + COLUMNS + " FROM webhook.delivery WHERE tenant_id = :tenantId "
                        + "AND (CAST(:endpointId AS uuid) IS NULL OR endpoint_id = :endpointId) "
                        + "AND (CAST(:status AS text) IS NULL OR status = :status) "
                        + "AND (CAST(:from AS timestamptz) IS NULL OR created_at >= :from) "
                        + "AND (CAST(:to AS timestamptz) IS NULL OR created_at < :to) "
                        + "ORDER BY created_at DESC, id LIMIT :limit")
                .param("tenantId", tenantId)
                .param("endpointId", filter.endpointId(), java.sql.Types.OTHER)
                .param("status", filter.status() == null ? null : filter.status().name(), java.sql.Types.VARCHAR)
                .param("from", timestamp(filter.from()), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .param("to", timestamp(filter.to()), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .param("limit", filter.limit())
                .query(DeliveryRepository::row)
                .list();
    }

    public List<AttemptRow> attempts(UUID deliveryId) {
        return jdbc.sql("""
                SELECT attempt_no, started_at, duration_ms, http_status, error, response_snippet
                FROM   webhook.delivery_attempt WHERE delivery_id = :deliveryId ORDER BY started_at, id
                """)
                .param("deliveryId", deliveryId)
                .query((rs, rowNum) -> new AttemptRow(
                        rs.getInt("attempt_no"),
                        rs.getTimestamp("started_at").toInstant(),
                        rs.getObject("duration_ms", Integer.class),
                        rs.getObject("http_status", Integer.class),
                        rs.getString("error"),
                        rs.getString("response_snippet")))
                .list();
    }

    private static OffsetDateTime timestamp(Instant instant) {
        // The PostgreSQL driver maps OffsetDateTime to timestamptz.
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static DeliveryRow row(ResultSet rs, int rowNum) throws SQLException {
        return new DeliveryRow(
                rs.getObject("id", UUID.class),
                rs.getObject("event_id", UUID.class),
                rs.getObject("endpoint_id", UUID.class),
                DeliveryStatus.valueOf(rs.getString("status")),
                rs.getObject("replay_of", UUID.class),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}

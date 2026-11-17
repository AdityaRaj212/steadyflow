package dev.adityaraj.steadyflow.webhook.event;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for {@code webhook.event}. */
@Repository
public class EventRepository {

    public record EventRow(UUID id, String eventType, String idempotencyKey, byte[] requestHash, int payloadBytes,
                           Instant createdAt) {
    }

    private static final String COLUMNS =
            "id, event_type, idempotency_key, request_hash, octet_length(payload) AS payload_bytes, created_at";

    private final JdbcClient jdbc;

    public EventRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts unless this tenant already used the key. A concurrent insert with the same key waits on the
     * unique index until the other transaction ends, then reports a conflict, so exactly one wins.
     *
     * @return true if inserted
     */
    public boolean insertIfAbsent(UUID id, UUID tenantId, String eventType, byte[] payload, String idempotencyKey,
                                  byte[] requestHash) {
        return jdbc.sql("""
                INSERT INTO webhook.event (id, tenant_id, event_type, payload, idempotency_key, request_hash)
                VALUES (:id, :tenantId, :eventType, :payload, :key, :hash)
                ON CONFLICT ON CONSTRAINT event_idempotent DO NOTHING
                """)
                .param("id", id)
                .param("tenantId", tenantId)
                .param("eventType", eventType)
                .param("payload", payload)
                .param("key", idempotencyKey)
                .param("hash", requestHash)
                .update() == 1;
    }

    public Optional<EventRow> findByKey(UUID tenantId, String idempotencyKey) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM webhook.event WHERE tenant_id = :tenantId AND idempotency_key = :key")
                .param("tenantId", tenantId)
                .param("key", idempotencyKey)
                .query(EventRepository::row)
                .optional();
    }

    public Optional<EventRow> find(UUID tenantId, UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM webhook.event WHERE id = :id AND tenant_id = :tenantId")
                .param("id", id)
                .param("tenantId", tenantId)
                .query(EventRepository::row)
                .optional();
    }

    private static EventRow row(ResultSet rs, int rowNum) throws SQLException {
        return new EventRow(
                rs.getObject("id", UUID.class),
                rs.getString("event_type"),
                rs.getString("idempotency_key"),
                rs.getBytes("request_hash"),
                rs.getInt("payload_bytes"),
                rs.getTimestamp("created_at").toInstant());
    }
}

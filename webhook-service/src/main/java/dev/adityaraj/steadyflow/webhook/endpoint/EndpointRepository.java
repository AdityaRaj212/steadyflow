package dev.adityaraj.steadyflow.webhook.endpoint;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.support.AbstractSqlTypeValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * SQL for {@code webhook.endpoint} and {@code webhook.endpoint_secret}. Every tenant-facing query takes the
 * tenant id, so one tenant can't read or change another's endpoints (design.md section 6.1).
 * Deleted endpoints are invisible here; their rows stay so the delivery log can still refer to them.
 */
@Repository
public class EndpointRepository {

    public record EndpointRow(UUID id, UUID tenantId, String url, List<String> eventTypes, boolean enabled,
                              Instant createdAt, Instant updatedAt) {
    }

    private static final String COLUMNS = "id, tenant_id, url, event_types, enabled, created_at, updated_at";

    private final JdbcClient jdbc;

    public EndpointRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public EndpointRow insert(UUID id, UUID tenantId, String url, List<String> eventTypes) {
        return jdbc.sql("INSERT INTO webhook.endpoint (id, tenant_id, url, event_types) "
                        + "VALUES (:id, :tenantId, :url, :eventTypes) RETURNING " + COLUMNS)
                .param("id", id)
                .param("tenantId", tenantId)
                .param("url", url)
                .param("eventTypes", textArray(eventTypes))
                .query(EndpointRepository::row)
                .single();
    }

    public void insertSecret(UUID id, UUID endpointId, byte[] key) {
        jdbc.sql("""
                INSERT INTO webhook.endpoint_secret (id, endpoint_id, secret, secret_format)
                VALUES (:id, :endpointId, :secret, 'PLAINTEXT')
                """)
                .param("id", id)
                .param("endpointId", endpointId)
                .param("secret", key)
                .update();
    }

    public Optional<EndpointRow> find(UUID tenantId, UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM webhook.endpoint "
                        + "WHERE id = :id AND tenant_id = :tenantId AND deleted_at IS NULL")
                .param("id", id)
                .param("tenantId", tenantId)
                .query(EndpointRepository::row)
                .optional();
    }

    public List<EndpointRow> list(UUID tenantId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM webhook.endpoint "
                        + "WHERE tenant_id = :tenantId AND deleted_at IS NULL ORDER BY created_at, id")
                .param("tenantId", tenantId)
                .query(EndpointRepository::row)
                .list();
    }

    /** Replaces url, event types and enabled flag; the caller merges a partial update first. */
    public Optional<EndpointRow> update(UUID tenantId, UUID id, String url, List<String> eventTypes, boolean enabled) {
        return jdbc.sql("UPDATE webhook.endpoint SET url = :url, event_types = :eventTypes, enabled = :enabled, "
                        + "updated_at = now() WHERE id = :id AND tenant_id = :tenantId AND deleted_at IS NULL "
                        + "RETURNING " + COLUMNS)
                .param("id", id)
                .param("tenantId", tenantId)
                .param("url", url)
                .param("eventTypes", textArray(eventTypes))
                .param("enabled", enabled)
                .query(EndpointRepository::row)
                .optional();
    }

    public boolean softDelete(UUID tenantId, UUID id) {
        return jdbc.sql("UPDATE webhook.endpoint SET deleted_at = now(), updated_at = now() "
                        + "WHERE id = :id AND tenant_id = :tenantId AND deleted_at IS NULL")
                .param("id", id)
                .param("tenantId", tenantId)
                .update() == 1;
    }

    /** Enabled, undeleted endpoints of this tenant subscribed to the type, directly or through {@code *}. */
    public List<UUID> subscribedTo(UUID tenantId, String eventType) {
        return jdbc.sql("""
                SELECT id FROM webhook.endpoint
                WHERE  tenant_id = :tenantId AND enabled AND deleted_at IS NULL
                  AND  (:eventType = ANY (event_types) OR '*' = ANY (event_types))
                ORDER BY id
                """)
                .param("tenantId", tenantId)
                .param("eventType", eventType)
                .query(UUID.class)
                .list();
    }

    /**
     * HMAC keys to sign with now, newest first: the current secret, plus during rotation (M4) the previous
     * one until it expires. Used by the delivery step, which has no tenant context, so not tenant-scoped.
     */
    public List<byte[]> currentSecretKeys(UUID endpointId) {
        return jdbc.sql("""
                SELECT secret, secret_format FROM webhook.endpoint_secret
                WHERE  endpoint_id = :endpointId AND (expires_at IS NULL OR expires_at > now())
                ORDER BY created_at DESC, id
                """)
                .param("endpointId", endpointId)
                .query((rs, rowNum) -> {
                    String format = rs.getString("secret_format");
                    if (!"PLAINTEXT".equals(format)) {
                        // ADR 0011: other formats arrive with their reader; fail loudly rather than sign wrongly.
                        throw new IllegalStateException("unsupported secret_format " + format + " for endpoint " + endpointId);
                    }
                    return rs.getBytes("secret");
                })
                .list();
    }

    private static AbstractSqlTypeValue textArray(List<String> values) {
        // Named-parameter expansion would turn a collection into an IN list, so build a real SQL array.
        return new AbstractSqlTypeValue() {
            @Override
            protected Object createTypeValue(java.sql.Connection connection, int sqlType, String typeName)
                    throws SQLException {
                return connection.createArrayOf("text", values.toArray());
            }
        };
    }

    private static EndpointRow row(ResultSet rs, int rowNum) throws SQLException {
        Array types = rs.getArray("event_types");
        return new EndpointRow(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("url"),
                List.of((String[]) types.getArray()),
                rs.getBoolean("enabled"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}

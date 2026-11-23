package dev.adityaraj.steadyflow.webhook.endpoint;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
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

    /** A signing secret's metadata, never its value. {@code expiresAt} is null for the current secret. */
    public record SecretRow(UUID id, Instant createdAt, Instant expiresAt) {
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

    /**
     * Locks the tenant's endpoint row until the transaction ends, so two rotations of one endpoint run one
     * after the other (ADR 0025). False if the tenant has no such endpoint.
     */
    public boolean lockForUpdate(UUID tenantId, UUID id) {
        return jdbc.sql("""
                SELECT id FROM webhook.endpoint
                WHERE  id = :id AND tenant_id = :tenantId AND deleted_at IS NULL
                FOR UPDATE
                """)
                .param("id", id)
                .param("tenantId", tenantId)
                .query(UUID.class)
                .optional()
                .isPresent();
    }

    /**
     * ADR 0025: every active secret of the endpoint expires at {@code now() + grace} at the latest. An earlier
     * expiry is kept, so a rotation never extends one; a grace of zero ends them all now.
     */
    public void capActiveSecretExpiry(UUID endpointId, Duration grace) {
        jdbc.sql("""
                UPDATE webhook.endpoint_secret
                SET    expires_at = least(coalesce(expires_at, 'infinity'::timestamptz),
                                          now() + make_interval(secs => :grace))
                WHERE  endpoint_id = :endpointId AND (expires_at IS NULL OR expires_at > now())
                """)
                .param("endpointId", endpointId)
                .param("grace", grace.toMillis() / 1000.0)
                .update();
    }

    /** The endpoint's active secrets by the database clock, newest first. Metadata only. */
    public List<SecretRow> activeSecrets(UUID endpointId) {
        return jdbc.sql("""
                SELECT id, created_at, expires_at FROM webhook.endpoint_secret
                WHERE  endpoint_id = :endpointId AND (expires_at IS NULL OR expires_at > now())
                ORDER BY created_at DESC, id
                """)
                .param("endpointId", endpointId)
                .query((rs, rowNum) -> {
                    OffsetDateTime expiresAt = rs.getObject("expires_at", OffsetDateTime.class);
                    return new SecretRow(rs.getObject("id", UUID.class),
                            rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                            expiresAt == null ? null : expiresAt.toInstant());
                })
                .list();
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
     * HMAC keys to sign with now, newest first: the current secret, plus during rotation the previous ones
     * until they expire (ADR 0025). Used by the delivery step, which has no tenant context, so not tenant-scoped.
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

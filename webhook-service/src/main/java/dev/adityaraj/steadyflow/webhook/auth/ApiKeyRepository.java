package dev.adityaraj.steadyflow.webhook.auth;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * SQL for {@code webhook.api_key}. Every time comparison uses the database clock, the same one
 * authentication uses, so "expired" means the same thing everywhere.
 */
@Repository
public class ApiKeyRepository {

    /** What authentication needs about one key, computed with the database clock. */
    record KeyForAuth(UUID tenantId, byte[] secretHash, boolean revoked, boolean expired, String tenantStatus,
                      boolean lastUsedDue) {
    }

    /** A key as its tenant sees it: never the secret or its hash. Status is ACTIVE, REVOKED or EXPIRED. */
    public record KeyRow(UUID id, String keyId, String status, Instant createdAt, Instant expiresAt,
                         Instant revokedAt, Instant lastUsedAt) {
    }

    private static final String COLUMNS = """
            id, key_id, created_at, expires_at, revoked_at, last_used_at,
            CASE WHEN revoked_at IS NOT NULL THEN 'REVOKED'
                 WHEN expires_at <= now()    THEN 'EXPIRED'
                 ELSE 'ACTIVE' END AS status
            """;

    private final JdbcClient jdbc;

    public ApiKeyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts the key, unless {@code expiresAt} is not after the database's {@code now()}: then nothing is
     * inserted and the result is empty. A null {@code expiresAt} means the key never expires.
     */
    public Optional<KeyRow> insert(UUID id, UUID tenantId, String keyId, byte[] secretHash, Instant expiresAt) {
        return jdbc.sql("""
                INSERT INTO webhook.api_key (id, tenant_id, key_id, secret_hash, expires_at)
                SELECT :id, :tenantId, :keyId, :secretHash, CAST(:expiresAt AS timestamptz)
                WHERE  CAST(:expiresAt AS timestamptz) IS NULL OR CAST(:expiresAt AS timestamptz) > now()
                RETURNING\s""" + COLUMNS)
                .param("id", id)
                .param("tenantId", tenantId)
                .param("keyId", keyId)
                .param("secretHash", secretHash)
                .param("expiresAt", expiresAt == null ? null : expiresAt.atOffset(ZoneOffset.UTC))
                .query(ApiKeyRepository::row)
                .optional();
    }

    public List<KeyRow> list(UUID tenantId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM webhook.api_key WHERE tenant_id = :tenantId ORDER BY created_at, id")
                .param("tenantId", tenantId)
                .query(ApiKeyRepository::row)
                .list();
    }

    /**
     * Revokes one of the tenant's keys. Revoking it again keeps the first revocation time, so a retried
     * request changes nothing. Empty if the tenant has no such key.
     */
    public Optional<KeyRow> revoke(UUID tenantId, UUID id) {
        return jdbc.sql("""
                UPDATE webhook.api_key SET revoked_at = coalesce(revoked_at, now())
                WHERE  id = :id AND tenant_id = :tenantId
                RETURNING\s""" + COLUMNS)
                .param("id", id)
                .param("tenantId", tenantId)
                .query(ApiKeyRepository::row)
                .optional();
    }

    /**
     * {@code lastUsedDue} is true when {@code last_used_at} is unset or older than {@code lastUsedInterval},
     * so authentication only writes it when it is due.
     */
    Optional<KeyForAuth> findForAuth(String keyId, Duration lastUsedInterval) {
        return jdbc.sql("""
                SELECT k.tenant_id, k.secret_hash, t.status,
                       k.revoked_at IS NOT NULL                          AS revoked,
                       k.expires_at IS NOT NULL AND k.expires_at <= now() AS expired,
                       k.last_used_at IS NULL
                           OR k.last_used_at <= now() - make_interval(secs => :interval) AS last_used_due
                FROM   webhook.api_key k
                JOIN   webhook.tenant t ON t.id = k.tenant_id
                WHERE  k.key_id = :keyId
                """)
                .param("keyId", keyId)
                .param("interval", seconds(lastUsedInterval))
                .query((rs, rowNum) -> new KeyForAuth(
                        rs.getObject("tenant_id", UUID.class),
                        rs.getBytes("secret_hash"),
                        rs.getBoolean("revoked"),
                        rs.getBoolean("expired"),
                        rs.getString("status"),
                        rs.getBoolean("last_used_due")))
                .optional();
    }

    /**
     * Sets {@code last_used_at} to now, unless another request (on this or another API instance) already did
     * within the interval. So each key is written at most about once per interval, however busy it is.
     */
    void touchLastUsed(String keyId, Duration lastUsedInterval) {
        jdbc.sql("""
                UPDATE webhook.api_key SET last_used_at = now()
                WHERE  key_id = :keyId
                  AND  (last_used_at IS NULL OR last_used_at <= now() - make_interval(secs => :interval))
                """)
                .param("keyId", keyId)
                .param("interval", seconds(lastUsedInterval))
                .update();
    }

    private static double seconds(Duration duration) {
        return duration.toMillis() / 1000.0;
    }

    private static KeyRow row(ResultSet rs, int rowNum) throws SQLException {
        return new KeyRow(rs.getObject("id", UUID.class), rs.getString("key_id"), rs.getString("status"),
                instant(rs, "created_at"), instant(rs, "expires_at"), instant(rs, "revoked_at"),
                instant(rs, "last_used_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}

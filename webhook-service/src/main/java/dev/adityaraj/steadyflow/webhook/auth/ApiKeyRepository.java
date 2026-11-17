package dev.adityaraj.steadyflow.webhook.auth;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for {@code webhook.api_key}. */
@Repository
public class ApiKeyRepository {

    /** What authentication needs about one key, computed with the database clock. */
    record KeyForAuth(UUID tenantId, byte[] secretHash, boolean revoked, boolean expired, String tenantStatus) {
    }

    private final JdbcClient jdbc;

    public ApiKeyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID id, UUID tenantId, String keyId, byte[] secretHash) {
        jdbc.sql("""
                INSERT INTO webhook.api_key (id, tenant_id, key_id, secret_hash)
                VALUES (:id, :tenantId, :keyId, :secretHash)
                """)
                .param("id", id)
                .param("tenantId", tenantId)
                .param("keyId", keyId)
                .param("secretHash", secretHash)
                .update();
    }

    Optional<KeyForAuth> findForAuth(String keyId) {
        return jdbc.sql("""
                SELECT k.tenant_id, k.secret_hash, t.status,
                       k.revoked_at IS NOT NULL                          AS revoked,
                       k.expires_at IS NOT NULL AND k.expires_at <= now() AS expired
                FROM   webhook.api_key k
                JOIN   webhook.tenant t ON t.id = k.tenant_id
                WHERE  k.key_id = :keyId
                """)
                .param("keyId", keyId)
                .query((rs, rowNum) -> new KeyForAuth(
                        rs.getObject("tenant_id", UUID.class),
                        rs.getBytes("secret_hash"),
                        rs.getBoolean("revoked"),
                        rs.getBoolean("expired"),
                        rs.getString("status")))
                .optional();
    }
}

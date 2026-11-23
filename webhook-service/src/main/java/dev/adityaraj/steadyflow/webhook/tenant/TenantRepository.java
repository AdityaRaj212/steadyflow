package dev.adityaraj.steadyflow.webhook.tenant;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for {@code webhook.tenant}. */
@Repository
public class TenantRepository {

    public record TenantRow(UUID id, String name, String status, Instant createdAt) {
    }

    private final JdbcClient jdbc;

    public TenantRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts the tenant, or returns empty if a tenant with that name (ignoring case) already exists.
     * {@code ON CONFLICT DO NOTHING} keeps the caller's transaction usable, unlike catching a unique violation.
     */
    public Optional<TenantRow> insertIfNameFree(UUID id, String name) {
        return jdbc.sql("""
                INSERT INTO webhook.tenant (id, name, status) VALUES (:id, :name, 'ACTIVE')
                ON CONFLICT ((lower(name))) DO NOTHING
                RETURNING id, name, status, created_at
                """)
                .param("id", id)
                .param("name", name)
                .query(TenantRepository::row)
                .optional();
    }

    public boolean exists(UUID id) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM webhook.tenant WHERE id = :id)")
                .param("id", id)
                .query(Boolean.class)
                .single();
    }

    /** Sets the tenant's status; empty if there is no such tenant. Setting the status it already has is a no-op. */
    public Optional<TenantRow> setStatus(UUID id, String status) {
        return jdbc.sql("""
                UPDATE webhook.tenant SET status = :status WHERE id = :id
                RETURNING id, name, status, created_at
                """)
                .param("id", id)
                .param("status", status)
                .query(TenantRepository::row)
                .optional();
    }

    public List<TenantRow> list() {
        return jdbc.sql("SELECT id, name, status, created_at FROM webhook.tenant ORDER BY created_at, id")
                .query(TenantRepository::row)
                .list();
    }

    private static TenantRow row(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new TenantRow(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("status"),
                rs.getTimestamp("created_at").toInstant());
    }
}

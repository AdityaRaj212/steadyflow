package dev.adityaraj.steadyflow.webhook.ratelimit;

import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** {@code tenant_rate_limit}: the operator's per-tenant overrides (F-21). */
@Repository
public class TenantLimitRepository {

    private final JdbcClient jdbc;

    public TenantLimitRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Limit> find(UUID tenantId, LimitName name) {
        return jdbc.sql("SELECT rate, burst FROM webhook.tenant_rate_limit WHERE tenant_id = :tenant AND limit_name = :name")
                .param("tenant", tenantId)
                .param("name", name.key())
                .query((rs, rowNum) -> new Limit(rs.getDouble("rate"), rs.getInt("burst")))
                .optional();
    }

    Map<LimitName, Limit> all(UUID tenantId) {
        Map<LimitName, Limit> overrides = new EnumMap<>(LimitName.class);
        jdbc.sql("SELECT limit_name, rate, burst FROM webhook.tenant_rate_limit WHERE tenant_id = :tenant")
                .param("tenant", tenantId)
                .query(rs -> {
                    Limit limit = new Limit(rs.getDouble("rate"), rs.getInt("burst"));
                    // The CHECK constraint allows only known names.
                    LimitName.parse(rs.getString("limit_name")).ifPresent(name -> overrides.put(name, limit));
                });
        return overrides;
    }

    void save(UUID tenantId, LimitName name, Limit limit) {
        jdbc.sql("""
                INSERT INTO webhook.tenant_rate_limit (tenant_id, limit_name, rate, burst)
                VALUES (:tenant, :name, :rate, :burst)
                ON CONFLICT (tenant_id, limit_name) DO UPDATE SET rate = EXCLUDED.rate, burst = EXCLUDED.burst
                """)
                .param("tenant", tenantId)
                .param("name", name.key())
                .param("rate", limit.rate())
                .param("burst", limit.burst())
                .update();
    }

    void delete(UUID tenantId, LimitName name) {
        jdbc.sql("DELETE FROM webhook.tenant_rate_limit WHERE tenant_id = :tenant AND limit_name = :name")
                .param("tenant", tenantId)
                .param("name", name.key())
                .update();
    }
}

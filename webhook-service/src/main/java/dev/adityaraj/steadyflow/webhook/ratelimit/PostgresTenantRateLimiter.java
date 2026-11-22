package dev.adityaraj.steadyflow.webhook.ratelimit;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Tenant buckets in PostgreSQL (ADR 0017, design.md D15), so limits stay exact with any number of API
 * instances. One statement refills the bucket from the time since its last update, on the database clock,
 * and spends a token only if a whole one is there. It runs on its own (autocommit) before the request's work,
 * so the row lock lasts one statement.
 */
@Repository
public class PostgresTenantRateLimiter implements TenantRateLimiter {

    private final JdbcClient jdbc;
    private final TenantLimits limits;

    public PostgresTenantRateLimiter(JdbcClient jdbc, TenantLimits limits) {
        this.jdbc = jdbc;
        this.limits = limits;
    }

    @Override
    public Decision tryAcquire(UUID tenantId, LimitName name) {
        Limit limit = limits.effective(tenantId, name);
        // ON CONFLICT DO UPDATE ... WHERE: when the WHERE is false the row is neither updated nor returned
        // (PostgreSQL 18 docs, INSERT), so an empty result means "no whole token". Concurrent requests for the
        // same bucket queue on its row lock, so they can't spend the same token twice.
        boolean spent = jdbc.sql("""
                INSERT INTO webhook.rate_limit_bucket AS b (tenant_id, limit_name, tokens, updated_at)
                VALUES (:tenant, :name, :burst - 1, now())
                ON CONFLICT (tenant_id, limit_name) DO UPDATE
                SET    tokens     = LEAST(:burst, b.tokens + :rate * EXTRACT(EPOCH FROM now() - b.updated_at)::float8) - 1,
                       updated_at = now()
                WHERE  LEAST(:burst, b.tokens + :rate * EXTRACT(EPOCH FROM now() - b.updated_at)::float8) >= 1
                RETURNING b.tokens
                """)
                .param("tenant", tenantId)
                .param("name", name.key())
                .param("burst", limit.burst())
                .param("rate", limit.rate())
                .query(Double.class)
                .optional()
                .isPresent();
        // A refused bucket holds less than one token, so a token is back within 1/rate seconds: an upper bound,
        // without a second query to read the exact level.
        return spent ? new Decision.Allowed() : new Decision.Limited(TokenBucket.secondsUntilToken(0, limit.rate()));
    }
}

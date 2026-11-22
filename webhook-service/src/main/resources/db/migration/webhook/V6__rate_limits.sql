-- Rate limits (ADR 0017, F-21). One token bucket per tenant and limit, refilled from elapsed database time
-- and spent by one atomic upsert per request. Throwaway counters: losing them only resets the buckets.
CREATE TABLE webhook.rate_limit_bucket (
    tenant_id  uuid             NOT NULL REFERENCES webhook.tenant (id),
    limit_name text             NOT NULL,
    tokens     double precision NOT NULL,
    updated_at timestamptz      NOT NULL,
    PRIMARY KEY (tenant_id, limit_name)
);

-- Per-tenant overrides, set by the operator. A tenant without a row uses steadyflow.ratelimit.* defaults.
CREATE TABLE webhook.tenant_rate_limit (
    tenant_id  uuid             NOT NULL REFERENCES webhook.tenant (id),
    limit_name text             NOT NULL CHECK (limit_name IN ('ingest', 'management')),
    rate       double precision NOT NULL CHECK (rate > 0),  -- tokens per second
    burst      integer          NOT NULL CHECK (burst >= 1),
    PRIMARY KEY (tenant_id, limit_name)
);

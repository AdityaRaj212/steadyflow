-- Webhook tables (design.md section 4). Columns that later milestones need (rate-limit overrides,
-- circuit state) arrive with those milestones' migrations.

CREATE TABLE webhook.tenant (
    id         uuid        PRIMARY KEY,
    name       text        NOT NULL,
    status     text        NOT NULL,  -- ACTIVE or SUSPENDED
    created_at timestamptz NOT NULL DEFAULT now()
);

-- A key is "sf_<key_id>_<secret>". Only the SHA-256 of the secret is stored (ADR 0008).
CREATE TABLE webhook.api_key (
    id           uuid        PRIMARY KEY,
    tenant_id    uuid        NOT NULL REFERENCES webhook.tenant (id),
    key_id       text        NOT NULL UNIQUE,
    secret_hash  bytea       NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    expires_at   timestamptz,
    revoked_at   timestamptz,
    last_used_at timestamptz
);

CREATE INDEX api_key_tenant_idx ON webhook.api_key (tenant_id);

CREATE TABLE webhook.endpoint (
    id          uuid        PRIMARY KEY,
    tenant_id   uuid        NOT NULL REFERENCES webhook.tenant (id),
    url         text        NOT NULL,
    event_types text[]      NOT NULL,  -- subscribed types, or {'*'} for all
    enabled     boolean     NOT NULL DEFAULT true,
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    -- Soft delete: the endpoint's delivery log stays queryable after it is removed.
    deleted_at  timestamptz
);

CREATE INDEX endpoint_tenant_idx ON webhook.endpoint (tenant_id) WHERE deleted_at IS NULL;

-- Signing secrets are needed in the original to compute HMACs, so they can't be hashed (ADR 0011).
-- secret_format lets a later migration move to encryption without a breaking change.
CREATE TABLE webhook.endpoint_secret (
    id            uuid        PRIMARY KEY,
    endpoint_id   uuid        NOT NULL REFERENCES webhook.endpoint (id),
    secret        bytea       NOT NULL,
    secret_format text        NOT NULL,  -- PLAINTEXT now, AES_GCM_V1 later
    created_at    timestamptz NOT NULL DEFAULT now(),
    expires_at    timestamptz            -- null while current; set during rotation (M4)
);

CREATE INDEX endpoint_secret_endpoint_idx ON webhook.endpoint_secret (endpoint_id);

-- payload is bytea, not jsonb: receivers get, and signatures cover, exactly the bytes the tenant sent.
CREATE TABLE webhook.event (
    id              uuid        PRIMARY KEY,  -- the stable event ID, sent as webhook-id
    tenant_id       uuid        NOT NULL REFERENCES webhook.tenant (id),
    event_type      text        NOT NULL,
    payload         bytea       NOT NULL,
    idempotency_key text        NOT NULL,
    request_hash    bytea       NOT NULL,     -- detects a reused key with a different request
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT event_idempotent UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX event_tenant_created_idx ON webhook.event (tenant_id, created_at);

-- workflow_id points at engine.workflow_run but is deliberately not a foreign key:
-- the two modules' schemas stay independent (design.md section 4).
CREATE TABLE webhook.delivery (
    id          uuid        PRIMARY KEY,
    event_id    uuid        NOT NULL REFERENCES webhook.event (id),
    endpoint_id uuid        NOT NULL REFERENCES webhook.endpoint (id),
    tenant_id   uuid        NOT NULL REFERENCES webhook.tenant (id),
    workflow_id uuid        NOT NULL,
    status      text        NOT NULL,  -- PENDING, RETRYING, DELIVERED, DEAD_LETTERED
    replay_of   uuid        REFERENCES webhook.delivery (id),
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX delivery_event_idx ON webhook.delivery (event_id);
CREATE INDEX delivery_tenant_endpoint_created_idx ON webhook.delivery (tenant_id, endpoint_id, created_at);

-- Written before the HTTP call and finished by the completion hook. A row with duration_ms still null
-- means the attempt started and its outcome is unknown (the worker died or lost its lease, S-8).
CREATE TABLE webhook.delivery_attempt (
    id               bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    delivery_id      uuid        NOT NULL REFERENCES webhook.delivery (id),
    attempt_no       integer     NOT NULL,
    started_at       timestamptz NOT NULL DEFAULT now(),
    duration_ms      integer,
    http_status      integer,
    error            text,
    response_snippet text
);

CREATE INDEX delivery_attempt_delivery_idx ON webhook.delivery_attempt (delivery_id);

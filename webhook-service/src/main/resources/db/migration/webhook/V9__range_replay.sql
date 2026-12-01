-- Range replay (F-12, ADR 0029): one row per request, read by the tenant for progress and by each batch for its
-- cursor. The cursor is the (created_at, id) of the last original delivery handled, written in the same
-- transaction as that batch's replays.
CREATE TABLE webhook.range_replay (
    id                uuid        PRIMARY KEY,
    tenant_id         uuid        NOT NULL REFERENCES webhook.tenant (id),
    endpoint_id       uuid        NOT NULL REFERENCES webhook.endpoint (id),
    idempotency_key   text        NOT NULL,
    delivery_status   text        NOT NULL,  -- DELIVERED or DEAD_LETTERED: which deliveries to replay
    from_time         timestamptz NOT NULL,
    to_time           timestamptz NOT NULL,  -- as requested; batches also stop at created_at
    -- The engine run, not a foreign key (design.md section 4). Set in the transaction that inserts the row.
    workflow_id       uuid,
    state             text        NOT NULL DEFAULT 'RUNNING',  -- RUNNING, COMPLETED or FAILED
    cursor_created_at timestamptz,
    cursor_id         uuid,
    replayed          integer     NOT NULL DEFAULT 0,
    skipped           integer     NOT NULL DEFAULT 0,
    created_at        timestamptz NOT NULL DEFAULT now(),
    finished_at       timestamptz,
    CONSTRAINT range_replay_idempotent UNIQUE (tenant_id, endpoint_id, idempotency_key)
);

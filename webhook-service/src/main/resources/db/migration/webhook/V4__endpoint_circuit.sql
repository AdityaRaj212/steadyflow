-- Circuit breaker state per endpoint, shared by every worker (ADR 0012, design.md D10).
-- A row is created by an endpoint's first counted failure, so healthy endpoints never get one.
CREATE TABLE webhook.endpoint_circuit (
    endpoint_id          uuid        PRIMARY KEY REFERENCES webhook.endpoint (id),
    state                text        NOT NULL,            -- CLOSED, OPEN or HALF_OPEN
    consecutive_failures integer     NOT NULL DEFAULT 0,  -- counted failures since the last success, while CLOSED
    -- How many times in a row the circuit has opened without closing. The open period doubles with each.
    openings             integer     NOT NULL DEFAULT 0,
    -- OPEN: when a probe may be tried. HALF_OPEN: when the current probe's claim lapses, so a probe whose
    -- worker died doesn't hold the circuit half-open forever.
    open_until           timestamptz,
    probe_token          bigint      NOT NULL DEFAULT 0,  -- bumped by each probe claim; only that probe may close or reopen
    updated_at           timestamptz NOT NULL DEFAULT now()
);

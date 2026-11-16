-- Engine tables (design.md section 4). The engine knows nothing about tenants or webhooks:
-- partition_key is an opaque label the caller supplies, and input/output are opaque JSON documents.

CREATE TABLE engine.workflow_run (
    id              uuid        PRIMARY KEY,
    workflow_type   text        NOT NULL,
    idempotency_key text        NOT NULL,
    partition_key   text        NOT NULL,
    input           jsonb       NOT NULL,
    status          text        NOT NULL,  -- RUNNING, COMPLETED, DEAD_LETTERED, COMPENSATING, COMPENSATED
    current_step    integer     NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    -- Starting the same workflow twice with one key creates one run (ADR 0009).
    CONSTRAINT workflow_run_idempotent UNIQUE (workflow_type, idempotency_key)
);

CREATE TABLE engine.step_run (
    workflow_id uuid    NOT NULL REFERENCES engine.workflow_run (id),
    step_index  integer NOT NULL,
    status      text    NOT NULL,  -- PENDING, RUNNING, COMPLETED, FAILED
    output      jsonb,
    last_error  text,
    PRIMARY KEY (workflow_id, step_index)
);

-- The queue. A row exists only while work is pending or leased, so the table stays as small as the backlog.
-- "Due" and "leased" are the same row: a task is due when run_at has passed. The lease is run_at in the
-- future, and lease_token is the fencing token that every later write must match (ADR 0004).
CREATE TABLE engine.task (
    id            bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    workflow_id   uuid        NOT NULL REFERENCES engine.workflow_run (id),
    step_index    integer     NOT NULL,
    kind          text        NOT NULL,  -- EXECUTE or COMPENSATE
    partition_key text        NOT NULL,
    run_at        timestamptz NOT NULL,
    lease_token   bigint      NOT NULL DEFAULT 0,
    lease_owner   text,
    attempt       integer     NOT NULL DEFAULT 0,
    created_at    timestamptz NOT NULL DEFAULT now(),
    -- A workflow has at most one pending task, so a bug can never schedule a step twice.
    CONSTRAINT task_one_per_workflow UNIQUE (workflow_id)
);

CREATE INDEX task_run_at_idx ON engine.task (run_at);
CREATE INDEX task_partition_run_at_idx ON engine.task (partition_key, run_at);

-- One row per claim. Inserted when the attempt starts, finished when its outcome is known.
-- A worker that dies mid-attempt leaves the row with no outcome: the attempt happened, result unknown (S-8).
CREATE TABLE engine.step_attempt (
    id          bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    workflow_id uuid        NOT NULL REFERENCES engine.workflow_run (id),
    step_index  integer     NOT NULL,
    attempt     integer     NOT NULL,
    worker_id   text        NOT NULL,
    outcome     text,                   -- COMPLETED, RETRY, FAILED, or null while unknown
    error       text,
    started_at  timestamptz NOT NULL DEFAULT now(),
    finished_at timestamptz,
    -- Every claim increments the task's attempt counter, so (workflow, step, attempt) identifies one claim.
    CONSTRAINT step_attempt_one_per_claim UNIQUE (workflow_id, step_index, attempt)
);

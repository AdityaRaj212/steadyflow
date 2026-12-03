-- Sagas (F-15, ADR 0032): a step's compensation has attempts of its own, numbered from 1 like the step's. The kind
-- tells them apart and is part of the key, so the compensation's attempt 1 doesn't collide with the step's.
-- Adding a column with a constant default doesn't rewrite the table; every existing attempt was an execution.
-- Building the new unique index blocks writes to the table while it runs: short at the sizes retention keeps.
ALTER TABLE engine.step_attempt ADD COLUMN kind text NOT NULL DEFAULT 'EXECUTE';  -- EXECUTE or COMPENSATE
ALTER TABLE engine.step_attempt DROP CONSTRAINT step_attempt_one_per_claim;
ALTER TABLE engine.step_attempt
    ADD CONSTRAINT step_attempt_one_per_claim UNIQUE (workflow_id, step_index, kind, attempt);

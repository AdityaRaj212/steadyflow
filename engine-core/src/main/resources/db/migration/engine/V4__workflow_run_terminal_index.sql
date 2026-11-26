-- Retention (ADR 0016) finds finished runs by status and the time they finished (updated_at is set by the same
-- statement that makes a run terminal). Without this index every clean-up batch would scan the whole table.
-- It also serves the dead-letter gauge's count by status (ADR 0026).
CREATE INDEX workflow_run_status_updated_idx ON engine.workflow_run (status, updated_at);

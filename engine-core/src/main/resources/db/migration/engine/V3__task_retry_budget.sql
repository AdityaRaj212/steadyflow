-- Requeue (design.md section 5.4) gives a dead-lettered step a fresh retry budget. Attempt numbers keep
-- counting, so step_attempt stays unique per claim and the history reads 1, 2, 3, then 4, 5 after a requeue.
-- The retry limit applies to attempt - requeued_at_attempt: the attempts made since the last requeue.
ALTER TABLE engine.task ADD COLUMN requeued_at_attempt integer NOT NULL DEFAULT 0;

-- ADR 0024: a delivery held back (open circuit, full bulkhead) for max-age is dead-lettered. The age is
-- measured from coalesce(requeued_at, created_at), so a requeue gives the delivery a fresh max-age.
ALTER TABLE webhook.delivery ADD COLUMN requeued_at timestamptz;

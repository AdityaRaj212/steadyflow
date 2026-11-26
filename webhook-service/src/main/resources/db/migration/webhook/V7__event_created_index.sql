-- Retention (ADR 0016) looks for old events by creation time across all tenants. The existing index leads with
-- tenant_id, so it can't serve that; without this one every clean-up batch would scan the whole table.
CREATE INDEX event_created_idx ON webhook.event (created_at);

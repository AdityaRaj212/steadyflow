-- Tenant names are unique ignoring case (ADR 0021). The service strips surrounding spaces before insert.
-- On a database that already holds duplicate names this migration fails; resolve the duplicates first.
CREATE UNIQUE INDEX tenant_name_unique ON webhook.tenant (lower(name));

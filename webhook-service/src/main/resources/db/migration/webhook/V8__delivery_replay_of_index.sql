-- ADR 0028. delivery.replay_of references delivery.id, so every delivery that retention deletes makes PostgreSQL
-- look for rows that reference it. Without an index that is a scan of the whole table per deleted row. Partial,
-- because most deliveries aren't replays; PostgreSQL uses it for "replay_of = $1", since = never matches null.
CREATE INDEX delivery_replay_of_idx ON webhook.delivery (replay_of) WHERE replay_of IS NOT NULL;

-- Delivery latency of one advanced load run (loadtest/scenarios.js), by phase and endpoint group.
-- loadtest/run.sh runs this after the queue has drained. Prints one JSON array. It only reads.
--
-- phase  from the event's type: load.control, load.test or load.after (load.warmup is left out)
-- group  from the endpoint's name, the first part of its URL's last segment: quiet-t3-e0 is in "quiet"
--
-- Timestamps are PostgreSQL's now() in the statement that wrote them, so only the database clock is involved,
-- as in results.sql:
--   accepted       webhook.event.created_at, written by the ingest transaction that the 202 waits for
--   first attempt  min(webhook.delivery_attempt.started_at), inserted just before the HTTP call
--   finished       webhook.delivery.updated_at, set when the delivery became DELIVERED or DEAD_LETTERED
-- tail_s is how long after the group's last accepted event of the phase its last first attempt started. For a
-- backlog, it is how long the backlog took to clear once the phase's sending stopped.
\set ON_ERROR_STOP on

WITH per_delivery AS (
    SELECT split_part(e.event_type, '.', 2)                         AS phase,
           split_part(substring(ep.url FROM '/hooks/([^/]+)$'), '-', 1) AS grp,
           d.event_id,
           d.status,
           e.created_at                                             AS accepted_at,
           CASE WHEN d.status = 'DELIVERED' THEN d.updated_at END   AS delivered_at,
           a.first_attempt_at,
           coalesce(a.attempts, 0)                                  AS attempts
    FROM   webhook.delivery d
    JOIN   webhook.event e     ON e.id = d.event_id
    JOIN   webhook.endpoint ep ON ep.id = d.endpoint_id
    LEFT   JOIN LATERAL (
               SELECT min(x.started_at) AS first_attempt_at, count(*) AS attempts
               FROM   webhook.delivery_attempt x
               WHERE  x.delivery_id = d.id
           ) a ON true
    WHERE  e.event_type IN ('load.control', 'load.test', 'load.after')
),
ms AS (
    SELECT *,
           extract(epoch FROM first_attempt_at - accepted_at) * 1000 AS to_first_ms,
           extract(epoch FROM delivered_at - accepted_at) * 1000     AS to_delivered_ms
    FROM   per_delivery
),
rows AS (
    SELECT phase, grp,
           json_build_object(
               'phase',                      phase,
               'group',                      grp,
               'events',                     count(DISTINCT event_id),
               'events_span_s',              round(extract(epoch FROM max(accepted_at) - min(accepted_at))::numeric, 1),
               'deliveries',                 count(*),
               'delivered',                  count(*) FILTER (WHERE status = 'DELIVERED'),
               'dead_lettered',              count(*) FILTER (WHERE status = 'DEAD_LETTERED'),
               'unfinished',                 count(*) FILTER (WHERE status NOT IN ('DELIVERED', 'DEAD_LETTERED')),
               'never_attempted',            count(*) FILTER (WHERE first_attempt_at IS NULL),
               'with_more_than_one_attempt', count(*) FILTER (WHERE attempts > 1),
               'attempts',                   coalesce(sum(attempts), 0),
               'tail_s',                     round(extract(epoch FROM max(first_attempt_at) - max(accepted_at))::numeric, 1),
               'first_attempt_ms', json_build_object(
                   'p50', round(percentile_cont(0.50) WITHIN GROUP (ORDER BY to_first_ms)::numeric, 1),
                   'p95', round(percentile_cont(0.95) WITHIN GROUP (ORDER BY to_first_ms)::numeric, 1),
                   'p99', round(percentile_cont(0.99) WITHIN GROUP (ORDER BY to_first_ms)::numeric, 1),
                   'max', round(max(to_first_ms)::numeric, 1)),
               'delivered_ms', json_build_object(
                   'p50', round(percentile_cont(0.50) WITHIN GROUP (ORDER BY to_delivered_ms)::numeric, 1),
                   'p95', round(percentile_cont(0.95) WITHIN GROUP (ORDER BY to_delivered_ms)::numeric, 1),
                   'p99', round(percentile_cont(0.99) WITHIN GROUP (ORDER BY to_delivered_ms)::numeric, 1),
                   'max', round(max(to_delivered_ms)::numeric, 1))
           ) AS row
    FROM   ms
    GROUP  BY phase, grp
)
SELECT coalesce(json_agg(row ORDER BY array_position(ARRAY['control', 'test', 'after'], phase), grp), '[]')
FROM   rows;

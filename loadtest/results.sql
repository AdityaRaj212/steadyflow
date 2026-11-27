-- Delivery latency of one load run's measured phase (loadtest/run.sh runs this after the queue has drained).
-- Prints one JSON object. It only reads.
--
-- Every timestamp here is PostgreSQL's now() in the statement that wrote it, so only the database clock is
-- involved and no two machines' clocks are compared:
--   accepted       webhook.event.created_at, written by the ingest transaction that the 202 waits for
--   first attempt  min(webhook.delivery_attempt.started_at), inserted just before the HTTP call
--   finished       webhook.delivery.updated_at, set when the delivery became DELIVERED or DEAD_LETTERED
-- The requirement target is on accepted -> first attempt (p95 under 1 s). accepted -> delivered adds the
-- HTTP call and recording the result.
\set ON_ERROR_STOP on

WITH measured AS (
    SELECT id, created_at FROM webhook.event WHERE event_type = 'load.measure'
),
per_delivery AS (
    SELECT d.status,
           m.created_at                                          AS accepted_at,
           CASE WHEN d.status = 'DELIVERED' THEN d.updated_at END AS delivered_at,
           a.first_attempt_at,
           coalesce(a.attempts, 0)                               AS attempts
    FROM   webhook.delivery d
    JOIN   measured m ON m.id = d.event_id
    LEFT   JOIN LATERAL (
               SELECT min(x.started_at) AS first_attempt_at, count(*) AS attempts
               FROM   webhook.delivery_attempt x
               WHERE  x.delivery_id = d.id
           ) a ON true
),
ms AS (
    SELECT *,
           extract(epoch FROM first_attempt_at - accepted_at) * 1000 AS to_first_ms,
           extract(epoch FROM delivered_at - accepted_at) * 1000     AS to_delivered_ms
    FROM   per_delivery
)
SELECT json_build_object(
    'events',                     (SELECT count(*) FROM measured),
    'events_span_s',              (SELECT round(extract(epoch FROM max(created_at) - min(created_at))::numeric, 1) FROM measured),
    'deliveries',                 count(*),
    'delivered',                  count(*) FILTER (WHERE status = 'DELIVERED'),
    'dead_lettered',              count(*) FILTER (WHERE status = 'DEAD_LETTERED'),
    'unfinished',                 count(*) FILTER (WHERE status NOT IN ('DELIVERED', 'DEAD_LETTERED')),
    'never_attempted',            count(*) FILTER (WHERE first_attempt_at IS NULL),
    'with_more_than_one_attempt', count(*) FILTER (WHERE attempts > 1),
    'attempts',                   coalesce(sum(attempts), 0),
    'first_attempts_per_s',       round((count(first_attempt_at)
                                         / nullif(extract(epoch FROM max(first_attempt_at) - min(first_attempt_at)), 0))::numeric, 1),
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
)
FROM ms;

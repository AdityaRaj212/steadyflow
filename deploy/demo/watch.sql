-- A live view of what the engine and the webhook service have stored about recent deliveries.
-- deploy/demo/watch.sh runs this every second. It only reads; the temporary view vanishes with the session.
-- psql variables: tenant (a LIKE pattern for tenant names) and limit (how many recent deliveries).
-- To use these queries in a GUI client, replace :'tenant' and :limit with values.

\pset footer off
\pset null '-'

CREATE TEMP VIEW demo_delivery AS
SELECT d.id, d.workflow_id, d.status, d.created_at,
       split_part(e.url, '/hooks/', 2) AS endpoint
FROM   webhook.delivery d
JOIN   webhook.tenant   t ON t.id = d.tenant_id
JOIN   webhook.endpoint e ON e.id = d.endpoint_id
WHERE  t.name LIKE :'tenant'
ORDER  BY d.created_at DESC
LIMIT  :limit;

\echo '== engine.task: the queue. A row exists only while a step is waiting or leased; run_at is both "due at" and the lease expiry'
SELECT d.endpoint,
       k.id                                 AS task,
       k.attempt,
       k.requeued_at_attempt                AS budget_from,
       k.attempt - k.requeued_at_attempt    AS used,
       k.lease_token                        AS token,
       k.lease_owner                        AS owner,
       CASE
           WHEN k.lease_owner IS NOT NULL AND k.run_at > now()
               THEN 'LEASED, expires in ' || to_char(extract(epoch FROM k.run_at - now()), 'FM990.0') || 's'
           WHEN k.lease_owner IS NOT NULL
               THEN 'LEASE EXPIRED, any worker may claim it'
           WHEN k.run_at > now()
               THEN 'backing off, due in ' || to_char(extract(epoch FROM k.run_at - now()), 'FM990.0') || 's'
           ELSE 'due now'
       END                                  AS state
FROM   demo_delivery d
JOIN   engine.task k ON k.workflow_id = d.workflow_id
ORDER  BY d.created_at DESC;

\echo '== status: webhook.delivery next to the engine run that drives it'
SELECT d.endpoint,
       left(d.id::text, 8)            AS delivery,
       d.status                       AS delivery_status,
       w.status                       AS engine_run,
       s.status                       AS step,
       left(s.last_error, 70)         AS step_last_error
FROM   demo_delivery d
JOIN   engine.workflow_run w ON w.id = d.workflow_id
JOIN   engine.step_run     s ON s.workflow_id = d.workflow_id AND s.step_index = 0
ORDER  BY d.created_at DESC;

\echo '== engine.step_attempt: one row per claim that ran the handler (outcome "-" = running, or its worker never reported back)'
SELECT d.endpoint,
       a.attempt,
       a.worker_id                                                             AS worker,
       a.outcome,
       left(a.error, 50)                                                       AS error,
       to_char(extract(epoch FROM now() - a.started_at), 'FM9999990.0') || 's ago' AS started,
       to_char(extract(epoch FROM a.finished_at - a.started_at), 'FM9990.0') || 's' AS took,
       to_char(extract(epoch FROM a.started_at - lag(a.finished_at) OVER (PARTITION BY a.workflow_id ORDER BY a.attempt)),
               'FM9990.00') || 's'                                             AS waited_before
FROM   demo_delivery d
JOIN   engine.step_attempt a ON a.workflow_id = d.workflow_id
ORDER  BY d.created_at DESC, a.attempt;

\echo '== webhook.delivery_attempt: the tenant-visible log (duration "-" = outcome unknown: the call may have reached the receiver)'
SELECT d.endpoint,
       x.attempt_no,
       x.http_status,
       x.duration_ms,
       left(x.error, 50)                                                       AS error,
       to_char(extract(epoch FROM now() - x.started_at), 'FM9999990.0') || 's ago' AS started
FROM   demo_delivery d
JOIN   webhook.delivery_attempt x ON x.delivery_id = d.id
ORDER  BY d.created_at DESC, x.id;

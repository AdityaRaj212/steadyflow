-- Live view of a load run (loadtest/watch.sh redraws it every few seconds). It only reads.
-- Every query is bounded by an index or by the small engine.task table, so it costs the database little,
-- but not nothing: the runs reported in the README were made without it.

\pset footer off

\echo '== throughput over the last 10 s, from the database'
SELECT (SELECT count(*) FROM webhook.event
        WHERE created_at > now() - interval '10 seconds') / 10.0          AS events_accepted_per_s,
       -- delivery_attempt has no index on started_at; its id grows with every insert, so the last 20,000 ids
       -- (50 s at 400 attempts/s) are scanned by primary key instead of the whole table.
       (SELECT count(*) FROM webhook.delivery_attempt
        WHERE id > (SELECT coalesce(max(id), 0) - 20000 FROM webhook.delivery_attempt)
          AND started_at > now() - interval '10 seconds') / 10.0          AS attempts_started_per_s;

\echo '== engine.task: the queue. Due tasks wait for a worker; a growing oldest_due_s means the workers are behind'
SELECT count(*) FILTER (WHERE lease_owner IS NULL AND run_at <= now())    AS due,
       count(*) FILTER (WHERE lease_owner IS NOT NULL)                    AS leased,
       count(*) FILTER (WHERE lease_owner IS NULL AND run_at > now())     AS backing_off,
       coalesce(round(extract(epoch FROM now() - min(run_at)
                FILTER (WHERE lease_owner IS NULL AND run_at <= now()))::numeric, 2), 0) AS oldest_due_s
FROM   engine.task;

\echo '== events accepted 10 to 15 s ago: accepted -> first attempt, the latency the target is on'
SELECT count(*)                                                           AS deliveries,
       count(a.first_at)                                                  AS attempted,
       round(percentile_cont(0.50) WITHIN GROUP (ORDER BY extract(epoch FROM a.first_at - e.created_at) * 1000)::numeric, 1) AS p50_ms,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY extract(epoch FROM a.first_at - e.created_at) * 1000)::numeric, 1) AS p95_ms,
       round(max(extract(epoch FROM a.first_at - e.created_at) * 1000)::numeric, 1)                                         AS max_ms
FROM   webhook.event e
JOIN   webhook.delivery d ON d.event_id = e.id
LEFT   JOIN LATERAL (SELECT min(x.started_at) AS first_at FROM webhook.delivery_attempt x WHERE x.delivery_id = d.id) a ON true
WHERE  e.created_at BETWEEN now() - interval '15 seconds' AND now() - interval '10 seconds';

-- Re-runnable aggregations for a benchmark record.
--
-- Every query takes the run's key prefix, so nothing here counts the whole database: a query that
-- counts everything reports the history of every earlier run and calls it this one.
--
--   psql -v prefix='perf.perf-20261204T1450Z-base.B150.measure.' -f benchmarks/queries.sql
--
-- The prefix is `perf.<runId>.<scenario>.<window>.` and contains no secret: it is the idempotency
-- key prefix the sender used, which is how a run's events are found without a time window.

\set ON_ERROR_STOP on

-- 1. Accept -> outbox -> route. A left join on outbox and routing_run fans out if either has more
-- than one row per event; both are unique by (aggregate_id) and (event_id) respectively, so the
-- counts here are counts of events.
WITH run_events AS (
    SELECT a.id
    FROM accepted_event a
    JOIN event_source s ON s.id = a.source_id
    WHERE s.source_key = :'source'
      AND starts_with(a.external_idempotency_key, :'prefix')
)
SELECT count(*)                                            AS accepted,
       count(o.id)                                         AS outbox_present,
       count(*) FILTER (WHERE o.published_at IS NOT NULL)   AS outbox_published,
       count(r.event_id)                                   AS routing_recorded,
       count(*) FILTER (WHERE r.matched_count = 0)          AS no_match,
       coalesce(sum(r.matched_count), 0)                    AS matched_total
FROM run_events e
LEFT JOIN outbox_record o ON o.aggregate_type = 'EVENT' AND o.aggregate_id = e.id
LEFT JOIN routing_run r ON r.event_id = e.id;

-- 2. Per target: how many deliveries, how many succeeded, and the tail of each clock.
--    `completed_at - received_at` is what the sender experienced; `completed_at - created_at` is
--    the delivery stage alone and excludes routing.
SELECT t.target_key,
       count(*)                                                                    AS deliveries,
       count(*) FILTER (WHERE d.status = 'SUCCEEDED')                              AS succeeded,
       count(*) FILTER (WHERE d.status = 'FAILED')                                 AS failed,
       count(*) FILTER (WHERE d.status IN ('PENDING', 'DELIVERING'))               AS still_open,
       round(percentile_cont(0.5)  WITHIN GROUP (ORDER BY extract(epoch FROM (d.completed_at - a.received_at)) * 1000)::numeric, 0) AS received_to_done_p50,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY extract(epoch FROM (d.completed_at - a.received_at)) * 1000)::numeric, 0) AS received_to_done_p95,
       round(percentile_cont(0.99) WITHIN GROUP (ORDER BY extract(epoch FROM (d.completed_at - a.received_at)) * 1000)::numeric, 0) AS received_to_done_p99,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY extract(epoch FROM (d.completed_at - d.created_at)) * 1000)::numeric, 0)  AS delivery_stage_p95
FROM delivery d
JOIN delivery_target t ON t.id = d.target_id
JOIN accepted_event a  ON a.id = d.event_id
JOIN event_source s    ON s.id = a.source_id
WHERE s.source_key = :'source'
  AND starts_with(a.external_idempotency_key, :'prefix')
GROUP BY t.target_key
ORDER BY t.target_key;

-- 3. Attempts. `delivery_attempt` rows are HTTP requests; `delivery.attempts` counts claims, and a
--    claim that found every slot taken is retried without any request happening. The difference is
--    scheduling work that produced nothing, and it is the signal that named the bottleneck.
SELECT (SELECT count(*)
        FROM delivery_attempt at
        JOIN delivery d ON d.id = at.delivery_id
        JOIN accepted_event a ON a.id = d.event_id
        JOIN event_source s ON s.id = a.source_id
        WHERE s.source_key = :'source' AND starts_with(a.external_idempotency_key, :'prefix'))
       AS http_attempts,
       (SELECT coalesce(sum(d.attempts), 0)
        FROM delivery d
        JOIN accepted_event a ON a.id = d.event_id
        JOIN event_source s ON s.id = a.source_id
        WHERE s.source_key = :'source' AND starts_with(a.external_idempotency_key, :'prefix'))
       AS claims;

-- 4. Dispatch wait and attempt duration, split so a slow queue cannot be mistaken for a slow call.
SELECT round(percentile_cont(0.5)  WITHIN GROUP (ORDER BY extract(epoch FROM (x.first_started - d.created_at)) * 1000)::numeric, 0) AS dispatch_wait_p50,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY extract(epoch FROM (x.first_started - d.created_at)) * 1000)::numeric, 0) AS dispatch_wait_p95,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY at.duration_ms)::numeric, 0)                                             AS attempt_p95
FROM delivery d
JOIN LATERAL (SELECT min(started_at) AS first_started FROM delivery_attempt WHERE delivery_id = d.id) x ON true
LEFT JOIN delivery_attempt at ON at.delivery_id = d.id
JOIN accepted_event a ON a.id = d.event_id
JOIN event_source s ON s.id = a.source_id
WHERE s.source_key = :'source'
  AND starts_with(a.external_idempotency_key, :'prefix')
  AND x.first_started IS NOT NULL;

-- 5. The idempotency contract, from the rows rather than from the answers. One event per key is the
--    assertion that a 409 wrote nothing.
SELECT count(*)                             AS events,
       count(DISTINCT a.external_idempotency_key) AS distinct_keys,
       count(*) FILTER (WHERE a.payload_digest IS NULL) AS missing_digest
FROM accepted_event a
JOIN event_source s ON s.id = a.source_id
WHERE s.source_key = :'source'
  AND starts_with(a.external_idempotency_key, :'prefix');

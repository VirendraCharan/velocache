\set ON_ERROR_STOP on

EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)
SELECT id, endpoint, recorded_at, request_count, tenant_id
FROM traffic_log
WHERE tenant_id = :'tenant'
  AND endpoint = :'endpoint';

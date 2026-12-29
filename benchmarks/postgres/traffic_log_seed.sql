\set ON_ERROR_STOP on

-- Invoke with psql -v row_count=<30000|100000|500000>
--           -v profile=<uniform|skewed> -f traffic_log_seed.sql
WITH parameters AS (
    SELECT :'row_count'::bigint AS row_count,
           :'profile'::text AS profile
), generated AS (
    SELECT p.row_count,
           p.profile,
           sequence_number,
           (((sequence_number % 100) * 37
             + (sequence_number / 100) * 17) % 100)::integer AS distribution_slot
    FROM parameters p
    CROSS JOIN LATERAL generate_series(0, p.row_count - 1) AS s(sequence_number)
), assigned AS (
    SELECT row_count,
           profile,
           sequence_number,
           distribution_slot,
           CASE
               WHEN distribution_slot < 20 THEN 0
               WHEN distribution_slot < 25 THEN 56
               ELSE 1
                    + (((sequence_number / 100) * 75 + distribution_slot - 25) % 2914)
                    + CASE
                          WHEN ((sequence_number / 100) * 75 + distribution_slot - 25) % 2914 >= 55
                              THEN 1
                          ELSE 0
                      END
           END AS skewed_pair_id
    FROM generated
), paired AS (
    SELECT row_count,
           profile,
           sequence_number,
           CASE
               WHEN profile = 'uniform' THEN (sequence_number % 54)::integer
               ELSE (skewed_pair_id / 54)::integer
           END AS tenant_number,
           CASE
               WHEN profile = 'uniform' THEN ((sequence_number / 54) % 54)::integer
               ELSE (skewed_pair_id % 54)::integer
           END AS endpoint_number
    FROM assigned
)
INSERT INTO traffic_log (endpoint, recorded_at, request_count, tenant_id)
SELECT 'endpoint-' || lpad(endpoint_number::text, 3, '0'),
       TIMESTAMP '2025-01-01 00:00:00'
           + floor(sequence_number::numeric * 525600 / row_count)::double precision * INTERVAL '1 minute',
       (1 + (sequence_number * 37) % 1000)::integer,
       'tenant-' || lpad(tenant_number::text, 3, '0')
FROM paired;

# VeloCache

VeloCache is a Spring Boot caching middleware with Redis, PostgreSQL 17, a Python forecasting worker and a React dashboard. A simulated origin waits 200 ms on a cache miss. The worker looks for recurring traffic bursts so the app can warm the cache before the next one.

## Run locally with Docker Compose

1. From the repository root, copy `.env.example` to `.env` on a fresh checkout. Keep existing secrets on upgrades. Set the following four values.

   | Variable | Purpose |
   |---|---|
   | `POSTGRES_PASSWORD` | Strong, unique password for PostgreSQL user `velocache` in `velocache_db` |
   | `MYSQL_PASSWORD` | Required during Compose interpolation for the retained legacy service. Preserve the existing password on upgrades. |
   | `VELOCACHE_OPS_KEY` | Staff dashboard access |
   | `VELOCACHE_JWT_SECRET` | Persistent random signing secret of at least 32 UTF-8 bytes |

2. With Docker and the Compose plugin running, start the active services.

   ```sh
   docker compose config --quiet
   docker compose up -d --build postgres redis app forecaster dashboard
   docker compose ps
   ```

3. Check [API health](http://localhost:8080/api/health) and open the [dashboard](http://localhost:5173). Use `docker compose logs --tail 25 app` for startup diagnostics. Only ports 8080 and 5173 are published.

PostgreSQL 17 replaces MySQL as the active history database. Compose supplies `POSTGRES_DB`, `POSTGRES_USER` and the password to PostgreSQL and points Spring at `jdbc:postgresql://postgres:5432/velocache_db`. The app waits for healthy PostgreSQL and Redis. An unqualified `docker compose up` also starts MySQL. Existing installations retain MySQL data separately in `mysql-data`. PostgreSQL starts with its own `postgres-data` volume. Historical MySQL rows were never imported. Preserve both volumes on upgrades.

## Request and storage paths

- After authentication and the `USER` permission check, Redis attempts to record the request URI under the JWT `tenant_id` before rate limiting, including requests that later receive a quota rejection.
- `GET /api/data?endpoint=…` uses the supplied endpoint for the tenant's cache key. Concurrent misses share one load per key within a JVM. Cache writes use up to 10% downward TTL jitter from a default 120 seconds.
- `POST /api/track` explicitly saves the supplied endpoint and count with the authenticated tenant and recording time. `GET /api/stats/{endpoint}` reads that tenant's matching history without an ordering guarantee. Cache misses use the simulated origin independently of this history.
- [Flyway V1](src/main/resources/db/migration/V1__create_traffic_log.sql) creates `traffic_log` with an identity key and microsecond local timestamps. [V2](src/main/resources/db/migration/V2__index_traffic_log_tenant_endpoint.sql) adds a non-unique B-tree on `(tenant_id, endpoint)` for the history predicate. Hibernate validates the resulting schema at startup (`ddl-auto=validate`).

### Cache namespace cutover

Cache-aside, in-process single-flight and predictive warming use `velocache:cache-v2:<tenant-hex>:<endpoint-hex>`. Each component encodes the exact UTF-8 bytes as lowercase hex. Case and distinct Unicode representations are preserved. Coordinate the app instances and simulator cleanup tooling when upgrading. The new namespace starts cold and can temporarily increase origin load. Older and newer instances populate separate namespaces. Legacy cache keys expire on their existing TTLs without migration, scans, or deletion by the new version. Rolling back to the previous app restores the ambiguous key format and its cross-tenant isolation risk, even after the original keys have expired.

## Rate limiting and Redis failures

The default limit is 100 admitted requests per 60 seconds for each tenant and raw request URI. Public and staff dashboard requests use the servlet connection address and the default threshold. Query parameters and HTTP methods share the URI's quota. Behind a reverse proxy or NAT, clients can share one address and quota. The app does not read forwarded-address headers for rate limiting.

Configure the default threshold, shared window, and optional exact tenant overrides at startup. List values preserve punctuation and case. Use Unicode escapes in a `.properties` file or literal Unicode in YAML. For example, this override applies to the signed tenant ID `Team:é`.

```properties
velocache.rate-limit.default-limit=100
velocache.rate-limit.window=60s
velocache.rate-limit.tenant-overrides[0].tenant=Team:\u00E9
velocache.rate-limit.tenant-overrides[0].limit=150
```

Unknown tenants and all IP identities use the default. Thresholds must be positive integers. Windows must be positive whole milliseconds within the safe range for the doubled idle TTL. Blank or duplicate tenant IDs and invalid values prevent startup. Keep the effective policy identical across instances.

The limiter uses one Redis sorted set per key in `velocache:ratelimit-v2:<kind>:<identity-hex>:<uri-hex>`. The kind is `tenant` or `ip` and both hex fields encode the exact UTF-8 bytes. A Redis Lua script uses the primary's `TIME`, prunes scores at or before the cutoff, and adds a UUID member on admission. Admitted requests refresh the key's idle TTL to twice the window. Rejections do not add members or refresh TTL. The window assumes a common Redis primary with a stable wall clock. Redis clock steps, failover, and lost or expired quota state can affect the effective allowance.

| Condition | Response |
|---|---|
| Redis confirms quota exhaustion | `429` with `Retry-After` and `retryAfterSeconds` set to the configured window rounded up to whole seconds. |
| Limiter unavailable on authenticated requests, staff routes, or public reads | Admission continues. Staff routes still require the ops key. |
| Limiter unavailable on public `POST /api/public/simulate` or `POST /api/public/kill-redis` | `503` before either action runs. Demo cooldown and queue responses still apply when the actions run. |
| Redis traffic observation read fails on staff traffic series or staff/public forecast overlay | `503`. Independent public reads can continue. |

An exception, null script result, or unexpected script result makes the limiter unavailable. Each process logs at most one limiter warning per minute and logs the first valid decision it observes after a warning. A valid decision describes one check and cannot establish that every client has recovered.

A client timeout can occur after Redis has executed the script. Requests admitted during unavailability are never reconciled and may have consumed quota if Redis committed their checks. The limiter resumes using the available state after recovery. Missing keys start with a full allowance. Traffic observation and cache-aside retain their existing fallback behavior.

Coordinate rollout across app instances. The v2 namespace produces a one-time quota reset. Legacy keys expire under their existing TTLs without migration or deletion. Mixed versions enforce independent quotas. Rollback resumes surviving legacy quota state or starts with a full legacy allowance if it expired. Changing the configured window cannot recover previously pruned entries.

## Forecasting and identity

Every 30 seconds the exporter scans `velocache:traffic-v2:<tenantHex>:<endpointHex>`. Each component is lowercase hex of its exact UTF-8 bytes. The endpoint is the **request URI** (for example `/api/data`), independent of query parameters and posted history values. Each write adds a UUID member scored in epoch milliseconds, prunes observations at or before the 15-minute cutoff, and refreshes a 15-minute idle TTL in one Redis script. Reads apply the same cutoff at millisecond precision.

Observation timestamps and score cutoffs use the application's injected wall clock. The idle TTL starts when Redis executes the write script. Delayed writes and clock skew can affect which members remain in Redis and which observations are counted. The fixed-clock concurrency test covers simultaneous writes at the same timestamp. Its results do not establish correctness under clock skew or delayed writes.

New and reactivated traffic keys acquire the idle TTL. Untouched legacy keys may remain physically present, while reads exclude their expired observations. Redis key expiry does not remove previously exported CSV or forecast files.

Existing Redis TTLs remain active after application rollback because the previous writer neither refreshes nor clears them. As a result, observations written after rollback can expire within the intended 15-minute window, creating a temporary telemetry gap even while traffic continues. Application rollback cannot restore expired observations. If preserving those observations becomes necessary, a scoped TTL-handling procedure requires separate review.

Java and Python share `forecaster/v3/`. Each pair has a `<digest>-export.csv` and `<digest>-forecast.json`. The digest is lowercase SHA-256 hex over the tenant and URI in order, each prefixed by its UTF-8 byte length as an unsigned 32-bit big-endian integer. The CSV starts with `v3` and both quoted identifiers, followed by `epoch_minute,request_count`. Forecast JSON carries `schema_version: 3` and UTC timestamps with millisecond precision and a `Z` suffix. Python checks the export identity before forecasting. Java checks forecast identity against the filename and the dashboard checks the requested pair.

The worker and warmer poll every 30 seconds. Warming requires a high-confidence rhythm forecast for `/api/data`, a spike strictly in the future and at most 60 seconds away, and generation and latest observation ages of at most 15 minutes. The observation age starts at the bucket boundary. Keep v2 and root-level forecast files in place. V3 readers reject legacy schemas. Java skips publication if atomic replacement fails.

Compose mounts `./forecaster` read-write at `/app/forecaster` in both containers. The worker uses the `v3` directory beside its scripts. If you override Java’s `velocache.forecast-directory` (or `VELOCACHE_FORECAST_DIRECTORY`), point it at that same shared v3 data directory. Pass ordinary files through the mount since the Java readers reject symlinked forecast files.

## What you can see

The dashboard opens straight into a **public demo view** (no key), with three demo tenants:

- **demo-a, demo-b**: use **Simulate traffic** to send a short burst of 40 requests through the real cache path, and **Kill Redis (simulated)** to make that tenant behave as if Redis were unreachable for 30 seconds. Both buttons have per-tenant cooldowns. The outage is a per-tenant flag in the app; it never touches the shared Redis connection.
- **demo-rhythm**: an automated tenant that receives a burst of 40 requests every 5 minutes, plus one quiet request per minute in between. This is the one that lets the real forecaster and warmer act. After the first two bursts (about 10 minutes after startup), you will see a forecast marker and warming events. Visitors cannot add bursts to it.

A single burst can produce a low-confidence forecast. Predictive warming requires a repeating rhythm.

**Staff login** (top right) asks for your ops key and switches to the real tenants (`tenant-a`, `tenant-b`) through the key-protected routes.

## PostgreSQL history benchmark

Six synthetic datasets (uniform and skewed at 30k, 100k and 500k rows) contained 1,260,000 records. Across 480 measured `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)` plans, median execution time fell in **23 of 24** cases.

| Skewed 500k case | Matches | V1 | V1 + V2 |
|---|---:|---:|---:|
| Rare | 128 | 16.884 ms | 0.242 ms |
| Frequent | 100,000 | 21.633 ms | 30.226 ms |

The largest skewed index added approximately 3.41 MiB. These warm-cache, literal SQL measurements cover database execution only. Planning was timed separately. HTTP latency, production throughput, cold caches and write overhead were outside this experiment.

### Reproduce the comparison

Use a **new disposable PostgreSQL 17 container** with local `psql -U postgres` access and six empty databases named `<prefix>_<profile>_<size>` (profiles `uniform` and `skewed`, sizes `030k`, `100k` and `500k`). Use a fresh external evidence directory. The [benchmark sources](benchmarks/postgres/) assume these databases already exist.

1. Compile `benchmarks/postgres/FlywayV1Runner.java` with JDK 21 and the project's Maven runtime classpath. Include the compiler output and runtime dependencies on the Java classpath. Set `BENCH_MIGRATION_DIRECTORY` to `src/main/resources/db/migration` and supply `BENCH_JDBC_URL`, `BENCH_DB_USER` and `BENCH_DB_PASSWORD` privately for each database. Use a plain JDBC URL without credentials or query parameters.
2. For each database run `java -cp "<compiled classes and runtime classpath>" FlywayV1Runner 1 1` (target, expected migrations executed). Seed once with `psql` using `-v profile=uniform -v row_count=30000 -f benchmarks/postgres/traffic_log_seed.sql`, substituting the matching profile and numeric size. Run `ANALYZE traffic_log` in each.
3. From the repository root run the following in PowerShell with your container name, prefix and evidence path assigned to the variables.

   ```powershell
   .\benchmarks\postgres\run-workload.ps1 -ContainerName $container -DatabasePrefix $prefix -EvidenceDirectory $evidence -Phase baseline
   ```

4. On the same data run the Java command with `2 1`, then `2 0` to check repeat migration. Analyze each table again. Repeat the PowerShell command with `-Phase indexed`. Compare the phase summaries and raw plans for identical result counts. Each phase runs four pairs per database, three warmups and ten measurements per pair. The phase flag selects the output location only.

## Phase 4 cache benchmark

The published Phase 4 measurements used the previous minute-of-day forecast implementation. Future runs of the executable benchmark harness use the v3 forecast contract.

I compared cache-disabled, cache-aside and predictive warming using k6, three synthetic tenants and a simulated 200 ms origin. Each strategy ran three times, with the execution order rotated between rounds.

All 18,630 workload requests succeeded, with no dropped iterations. The average offered load was 1.38 requests per second. Separately, 88 token requests failed during setup before all nine runs acquired their tokens.

| Measured median across three runs | Disabled | Cache-aside | Predictive |
|---|---:|---:|---:|
| P50 | 208.09 ms | 7.72 ms | 7.76 ms |
| P95 | 211.41 ms | 12.29 ms | 11.77 ms |
| Burst-entry P99 | 215.83 ms | 215.16 ms | 14.41 ms |
| Request-triggered origin calls | 1,242 | 22 | 17 |
| Total origin calls | 1,242 | 22 | 26 |

Cache-aside provided most of the latency improvement. Compared with cache-aside, predictive warming reduced burst-entry P95 by 10.1% and P99 by 92.7% using median round-paired changes. It also increased total origin calls by 21.7%.

Each burst-entry P99 represents the slowest of 90 requests. These results describe a controlled periodic workload on one laptop.

[Full benchmark report, individual runs and verification instructions](benchmarks/results/phase-4/p4-20261230T182408Z-6a1e5a3c-96852ca66186/README.md)

I used AI coding assistants during development, testing and benchmark analysis. The benchmark report includes the measured results and their limitations.

## Historical HTTP cache benchmark

November 2026 measurements used a simulated 200 ms origin on one laptop. These predate the PostgreSQL cutover. Each configuration ran three times with synthetic traffic.

| Configuration | Runs | `/api/data` 200 responses | Median | P95 | P99 | Cache-hit ratio | Origin calls |
|---|---:|---:|---:|---:|---:|---:|---:|
| Cache disabled | 3 | 1014 | 221.878 ms | 239.211 ms | 243.289 ms | 0.0000% | 1014 |
| Cache-aside | 3 | 1262 | 21.396 ms | 37.416 ms | 45.436 ms | 99.2868% | 9 |
| Predictive warming | 3 | 1266 | 18.853 ms | 36.709 ms | 40.133 ms | 99.2891% | 14 |

There were 0 HTTP 429 responses, 0 transport errors and 0 other `/api/data` status errors in all three configurations. The cache-disabled run had no cache hits. The cache-aside and predictive-warming runs had nearly identical cache-hit ratios.

Across the three predictive-warming runs, 5 warming events were observed. These measurements do not establish statistical superiority or production-scale performance. They show the mechanism on one laptop with simulated traffic, a simulated 200 ms origin and a 900-second run for each repetition.

## How the forecaster decides

- **Rhythm detector** (`method: rhythm`, confidence `high`): finds peak minutes (at least 80% of the busiest minute), groups them into bursts, and needs at least two bursts. It predicts the next burst start by repeating the last gap. The busiest minute must also be at least 1.5 times the quietest one.
- **Trend fallback** (`method: trend`, confidence `low`): a linear regression over up to 15 populated minute buckets. A predicted trend spike has low confidence. Without a qualifying spike the worker reports `none`.
- Fewer than 5 populated minute buckets yield `low` with `insufficient_history`.

## Tests and development

On pushes to `main` and pull requests targeting `main`, [GitHub Actions](.github/workflows/ci.yml) runs two jobs on Ubuntu 24.04. The Java 21 job checks Docker availability and runs Maven tests with Testcontainers. The Python 3.11 job runs the simulator and forecaster suites separately.

Java 21 integration tests use disposable PostgreSQL and Redis Testcontainers. Docker must be available. For Python use an isolated environment with `requests` and the packages in `forecaster/requirements.txt`.

Run the Java tests on Windows with PowerShell

```powershell
.\mvnw.cmd clean test
```

On Linux, use the shell wrapper

```sh
sh ./mvnw clean test
```

Run both Python suites on either platform

```sh
python -m unittest discover -s simulator -p "test*.py" -v
python -m unittest discover -s forecaster -p "test*.py" -v
```

For IDE development provide local PostgreSQL 17 (`velocache_db` owned by `velocache`) and Redis. Copy `src/main/resources/application.properties.example` to ignored `application.properties`. Supply `POSTGRES_PASSWORD` and `VELOCACHE_JWT_SECRET` to the process, and set `VELOCACHE_OPS_KEY` for staff access. Compose uses the example file plus runtime environment overrides. Run the app from the repository root, `python forecaster/run_forecaster_loop.py` in another terminal and `npm install` then `npm run dev` in `dashboard/`.

For local simulator use, set the server's `VELOCACHE_DEV_TOKEN_SECRET` in `.env` and enable the dev profile with `docker compose -f docker-compose.yml -f docker-compose.dev.yml up -d postgres redis app forecaster dashboard`. Supply the same value to the simulator process as `VELOCACHE_DEV_SECRET`. The dev-only endpoint validates the requested tenant and returns a plain bearer token with `Cache-Control: no-store`. Its credential can issue for any valid tenant, so keep `dev` off on publicly reachable instances.

## Security notes

- Tenant API authentication requires a verified HMAC signature, configured `iss` and `aud`, nonblank `sub`, exact `tenant_id`, `iat`, `exp`, and a roles array of nonblank strings. Tenant IDs preserve case, spacing, and valid Unicode without normalization. They must be nonblank UTF-8, contain no NUL, and fit the 255-character history column.
- The defaults for `VELOCACHE_JWT_ISSUER` and `VELOCACHE_JWT_AUDIENCE` are `velocache` and `velocache-api`. The audience must match exactly as a string or as a member of an array of nonblank strings. Supply timestamps as whole Unix seconds. Issued tokens last 24 hours, the maximum accepted interval from issue time to expiration. Expiration must follow issuance and any `nbf`. Verification allows 30 seconds of clock skew against the server clock for `iat`, `exp`, and optional `nbf`. Keep clocks synchronized and use separate signing keys for separate trust environments.
- Missing or invalid credentials return `401`. Valid credentials without the exact `USER` role return `403`. Both checks precede telemetry, quota consumption, and controller work. Tenant queries, bodies, and arbitrary headers cannot replace the verified claim.
- A persistent signing key is required by default. Keep the same signing bytes, issuer, and audience across replicas and restarts. The app selects HS256, HS384 or HS512 starting at 32, 48 or 64 UTF-8 bytes respectively. Rotation replaces the single verification key and invalidates outstanding tokens. There is no overlap period.
- Reissue all tokens from earlier versions. They lack required claims and will fail on upgraded replicas during a mixed-version rollout. Coordinate token issuance and the app cutover across replicas.
- With `velocache.jwt.allow-ephemeral=true`, a missing key generates a process-local key only when `local` or `test` is explicitly active. The only additional profile permitted in that mode is `dev`. Restarting the process or using another replica invalidates those tokens. Combining `dev` with `prod` or `production` fails startup even with persistent signing.
- The staff routes (`/api/dashboard/**`) need the `X-Ops-Key` header, compared in constant time. If no key is configured, every request is rejected.
- The public routes (`/api/public/**`) include two rate-limited demo actions. Tenant-specific routes enforce the demo allow-list. Reserve demo identities for intentionally public data. Public benchmark publication defaults off. Set `VELOCACHE_PUBLIC_BENCHMARK_ENABLED=true` only after reviewing `simulator/results/benchmark-latest.json` for public release. The authorized staff benchmark route remains available when the file exists.
- The packaged Actuator configuration exposes health without details and leaves metrics available for internal collection and dashboard use. CORS on dashboard and public routes allows one configured origin (`velocache.cors.allowed-origin`, default `http://localhost:5173`). The local Compose ports use HTTP. Keep secrets out of Git and require TLS and restricted network access before making the service reachable outside the local environment.
- Rolling back also restores the previous JWT claim policy, packaged Actuator metrics exposure, example credential defaults, and automatic publication of any mounted benchmark artifact. Review the mounted files and access restrictions before returning an earlier app image to service.

## Known limitations

- Single-flight coordination applies within one JVM. Warming can overlap an origin load. Metrics reset on restart.
- Forecasts omit empty minutes. Polling delays and partially populated buckets can affect predictions.
- Redis stores one entry per tracked request. Limits on endpoint cardinality and telemetry resource use remain follow-up work.
- The origin and demo traffic are simulated. Public deployment remains pending.

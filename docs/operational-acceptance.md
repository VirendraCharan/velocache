# Phase 5 operational acceptance

| Item | Recorded result |
| --- | --- |
| Acceptance date | 2 January 2027 (IST) |
| Acceptance revision | [`c613638cdeeff86cd9dcb993a8b692b10a20bbfc`](https://github.com/VirendraCharan/velocache/commit/c613638cdeeff86cd9dcb993a8b692b10a20bbfc) |
| Environment | Isolated local Compose project from a fresh export, with disposable storage, generated credentials and loopback ports |
| Hosted CI | [Post-merge CI #13](https://github.com/VirendraCharan/velocache/actions/runs/53195043856) passed its Java and Python jobs for this revision |

## Verification totals

| Evidence | Result |
| --- | ---: |
| Java regression | 183/183 |
| Python simulator | 10/10 |
| Python forecaster | 18/18 |
| Primary application regression subtotal | **211/211** |
| Offline k6 workload checks | 17/17 |
| Historical publication tests | 14/14 |
| **Total distinct regression executions** | **242/242** |
| Operational acceptance | **14/14** |
| Actual Dockerfile builds | **3/3** |

The local regression total is 211 application checks, 17 offline JavaScript checks with simulated k6 APIs, and 14 publication tests. It records zero failures, errors or skips. The operational checks and image builds are separate measures. The offline historical verifier also passed against existing evidence, checking 11 export checksums, 13 publication checksums, nine runs, 81 percentiles and paired changes. Phase 5 did not repeat the performance benchmark.

## Operational observations

| Check | Observed result |
| --- | --- |
| A. Image builds and packaging | Built the app, worker and dashboard from their Dockerfiles. The packaged Spring properties matched the tracked example. The inspected JAR contained neither test classes nor a local `.env`. |
| B. Clean startup | The five active services started. PostgreSQL accepted connections and Redis returned `PONG`. Flyway recorded one successful application of each migration, V1 and V2, and Hibernate initialized with schema validation enabled. |
| C. Liveness and static delivery | `/api/health` returned `200`. Aggregate Actuator health was `UP` with component details hidden. Nginx returned `200` with dashboard asset references. |
| D. Authentication and tenant isolation | Anonymous data access returned `401`. Valid dev tokens were issued with `Cache-Control: no-store`. Responses were tenant-specific, and a second tenant saw no history for the first tenant's marker. |
| E. Cache behavior | The first tenant recorded a miss then a hit. The second tenant independently recorded a miss. |
| F. History and observations | A submitted history record was readable through the tenant API. Redis and the staff traffic series separately showed observations for the data request URI. |
| G. Warming and expired control | Java exported five seeded minute buckets and Python emitted a high-confidence rhythm forecast. Java warmed the cache approximately **45 seconds** before the predicted spike. The first client request was a hit. A separate expired forecast produced neither a warming event nor a cache entry. |
| H. PostgreSQL outage and recovery | History returned HTTP **500 after approximately 30 seconds** of connection acquisition. Aggregate health returned `503` and application liveness stayed `200`. The data path continued to return `200`. After a controlled restart and then container recreation with the same volume, the exact history marker, successful migrations and indexes were present. |
| I. Redis outage policies | Authenticated data reads returned the simulated origin value. Both public mutations returned `503` before side effects, and affected staff telemetry and staff/public overlays returned `503`. Independent public status and counters remained readable. Liveness stayed `200` while aggregate health returned `503`. |
| J. Same-process Redis recovery | The application container and process start time were unchanged and the restart count stayed at zero. After controlled Redis stop/start, new misses, hits, observations and quota admissions worked. An exhausted quota returned `429` with `Retry-After: 60`. Sampled keys survived with their TTLs continuing to decrease. |
| K. Application restart | After an intentional app restart, the original still-valid JWT worked with the same persistent signing settings. History remained tenant-scoped. |
| L. Worker restart | Java wrote a pending CSV while the worker was stopped. After restart the worker produced a v3 forecast and retained the earlier file. |
| M. Packaged security | The standard profile returned `404` for dev issuance. A wrong credential in the dev profile returned `403`. Staff stats required the ops key. Public stats rejected a non-demo tenant and benchmark publication was off by default. The tested Actuator metrics URLs returned `401` anonymously and `404` with a valid bearer. |
| N. Cleanup | The disposable project's containers, volumes and network were removed. The pre-existing resource inventory was restored. |

The warming lead above is a single synthetic observation. It verifies the path from export through forecast and cache population for that pattern. Forecast coverage and accuracy under general traffic remain unmeasured. Redis recovery covered a controlled restart with RDB enabled and AOF disabled. Abrupt loss, Redis recreation and failover remain unverified. Static dashboard delivery and API checks passed separately. Browser-to-API integration and public deployment remain outside this acceptance. The PostgreSQL error response and acquisition delay remain operational limitations.

[Standard setup and smoke checks](local-development.md) · [Source architecture](architecture.md)

## P3 browser verification

On **2 January 2027**, P3 verified the public dashboard in the Chromium-based IntelliJ IDE Browser against the same tracked revision in a fresh Compose project. Docker Desktop used Linux engine 29.7.2 and Compose 5.5.1. Nginx served the dashboard at `http://localhost:5173`. The JavaScript used `http://localhost:8080` for its API calls, and Spring allowed the exact dashboard origin. Both ports were published on loopback. MySQL and the dev issuer stayed off. The stack used fresh PostgreSQL and Redis storage, a separate forecast and simulator directory, and temporary credentials.

| Browser check | Observed result |
| --- | --- |
| Page and assets | HTML, JavaScript and CSS returned HTTP `200`. The VeloCache dashboard rendered. |
| API and CORS | Tenants, status, forecast overlay, cache stats and warming events returned HTTP `200`. The overlay response carried `Access-Control-Allow-Origin: http://localhost:5173`. No unexpected CORS failures or JavaScript console errors were observed. |
| Public tenant selection | Selected `demo-rhythm` after using the simulation control for `demo-a`. The simulation POST returned HTTP `202` and the browser showed 39 hits and one miss for `demo-a`. |
| Error and recovery | Deliberate browser offline mode produced failed network requests and a visible “Failed to fetch” alert. Restoring the default network cleared the error, and polling returned HTTP `200` again. The transient loading state was not captured. |
| Traffic, forecast and warming | The `demo-rhythm` chart showed the scheduled bursts, a high-confidence forecast and the green warming marker. At capture it showed 118 hits, two misses and 120 requests. |

The built-in demo schedule generated three 40-request cache bursts, with separate quiet observations between bursts. After the first two bursts, Java's CSV export fed the Python worker, which published a high-confidence v3 rhythm forecast for **08:05 UTC**. The Java warmer then recorded a predictive write at **08:04:23 UTC** for `demo-rhythm` and `/api/data`. The 08:05 burst added 40 hits and no misses to the earlier 78 hits and two misses. The [public dashboard capture](assets/dashboard-rhythm.png) shows the 08:04 event and the next forecast marker at 08:10 UTC.

Separate direct HTTP checks confirmed application liveness and aggregate health at HTTP `200`, the predictive warming event at HTTP `200`, and the disabled public benchmark endpoint at HTTP `404`. This run used synthetic demo traffic. The Phase 5 acceptance above predates these browser observations. Staff browser access, general forecast accuracy and public deployment remain outside this verification.

## Earlier benchmarks

The [December Phase 4 report](../benchmarks/results/phase-4/p4-20261230T182408Z-6a1e5a3c-96852ca66186/README.md) includes the individual runs and the offline verification command. Its protocol 2 measurements predate the v3 UTC forecast contract used in Phase 5. The two earlier experiments below retain their original workloads and measurement boundaries.

### PostgreSQL history benchmark

Six synthetic datasets (uniform and skewed at 30k, 100k and 500k rows) contained 1,260,000 records. Across 480 measured `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)` plans, median execution time fell in **23 of 24** cases.

| Skewed 500k case | Matches | V1 | V1 + V2 |
|---|---:|---:|---:|
| Rare | 128 | 16.884 ms | 0.242 ms |
| Frequent | 100,000 | 21.633 ms | 30.226 ms |

The largest skewed index added approximately 3.41 MiB. These warm-cache, literal SQL measurements cover database execution only. Planning was timed separately. HTTP latency, production throughput, cold caches and write overhead were outside this experiment.

#### Reproduce the comparison

Use a **new disposable PostgreSQL 17 container** with local `psql -U postgres` access and six empty databases named `<prefix>_<profile>_<size>` (profiles `uniform` and `skewed`, sizes `030k`, `100k` and `500k`). Use a fresh external evidence directory. The [benchmark sources](../benchmarks/postgres/) assume these databases already exist.

1. Compile `benchmarks/postgres/FlywayV1Runner.java` with JDK 21 and the project's Maven runtime classpath. Include the compiler output and runtime dependencies on the Java classpath. Set `BENCH_MIGRATION_DIRECTORY` to `src/main/resources/db/migration` and supply `BENCH_JDBC_URL`, `BENCH_DB_USER` and `BENCH_DB_PASSWORD` privately for each database. Use a plain JDBC URL without credentials or query parameters.
2. For each database run `java -cp "<compiled classes and runtime classpath>" FlywayV1Runner 1 1` (target, expected migrations executed). Seed once with `psql` using `-v profile=uniform -v row_count=30000 -f benchmarks/postgres/traffic_log_seed.sql`, substituting the matching profile and numeric size. Run `ANALYZE traffic_log` in each.
3. From the repository root run the following in PowerShell with your container name, prefix and evidence path assigned to the variables.

   ```powershell
   .\benchmarks\postgres\run-workload.ps1 -ContainerName $container -DatabasePrefix $prefix -EvidenceDirectory $evidence -Phase baseline
   ```

4. On the same data run the Java command with `2 1`, then `2 0` to check repeat migration. Analyze each table again. Repeat the PowerShell command with `-Phase indexed`. Compare the phase summaries and raw plans for identical result counts. Each phase runs four pairs per database, three warmups and ten measurements per pair. The phase flag selects the output location only.

### November 2026 HTTP cache benchmark

November 2026 measurements used a simulated 200 ms origin on one laptop. These predate the PostgreSQL cutover. Each configuration ran three times with synthetic traffic.

| Configuration | Runs | `/api/data` 200 responses | Median | P95 | P99 | Cache-hit ratio | Origin calls |
|---|---:|---:|---:|---:|---:|---:|---:|
| Cache disabled | 3 | 1014 | 221.878 ms | 239.211 ms | 243.289 ms | 0.0000% | 1014 |
| Cache-aside | 3 | 1262 | 21.396 ms | 37.416 ms | 45.436 ms | 99.2868% | 9 |
| Predictive warming | 3 | 1266 | 18.853 ms | 36.709 ms | 40.133 ms | 99.2891% | 14 |

No HTTP 429 responses, transport errors or other `/api/data` status errors occurred across the three configurations. The cache-disabled run had no cache hits. The cache-aside and predictive-warming runs had nearly identical cache-hit ratios.

Across the three predictive-warming runs, 5 warming events were observed. Each repetition ran for 900 seconds with a simulated 200 ms origin. The workload and sample size support a descriptive comparison on that laptop.

## v1.0.0 dependency risk acceptance

The project owner accepted retaining JJWT 0.12.6 for v1.0.0. [CVE-2026-142242](https://osv.dev/vulnerability/GHSA-j78m-9g88-c867) affects compressed encrypted JWT processing. VeloCache uses signed HMAC JWTs and has no JWE decryption configuration. A bounded regression test confirmed that the protected route rejects an ordinary encrypted token with HTTP 401. The dependency advisory remains open. Review it before enabling JWE and re-evaluate when a fixed release is available.

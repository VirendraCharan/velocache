# Architecture

VeloCache uses Spring Boot for HTTP handling, authentication, cache-aside and scheduled jobs. Redis serves three independent paths: response caching, quotas and a rolling set of request observations. PostgreSQL 17 holds explicitly submitted history. The Python worker fits a simple model to recent request counts. React presents demo and staff views.

## System architecture

```mermaid
flowchart LR
    Client["Tenant API client"] -->|"Bearer JWT"| App["Spring Boot API and schedulers"]
    Browser["React dashboard in browser"] -->|"Public demo or staff API"| App
    App -->|"Response cache, quotas and observations"| Redis["Redis"]
    App -->|"Explicit history writes and tenant-scoped reads"| Postgres["PostgreSQL with Flyway"]
    App -->|"Fetch on miss or eligible forecast"| Origin["Simulated origin in the JVM"]
    App -->|"Writes epoch-minute CSV"| Files["Shared forecaster/v3 directory"]
    Files -->|"Reads exports"| Worker["Python forecasting worker"]
    Worker -->|"Writes UTC forecast JSON"| Files
    Files -->|"Reads and validates forecasts"| App
```

| Identity | Source | Used for |
| --- | --- | --- |
| Requested cache endpoint | The `endpoint` query parameter on `GET /api/data` | Response cache and process-local single-flight for the verified tenant |
| Observed request URI | The servlet request URI, such as `/api/data` | Authenticated request observations and the URI component of the quota key. Query parameters and methods share that URI's quota. |
| Submitted history endpoint | The body field on `POST /api/track` | A PostgreSQL row with the verified tenant, supplied count and recording time. `GET /api/stats/{endpoint}` reads that tenant's matching history. |

The data path and history path are independent. An ordinary data request attempts a Redis observation. PostgreSQL receives a history row only when a client explicitly submits one. Flyway [V1](../src/main/resources/db/migration/V1__create_traffic_log.sql) creates the table and [V2](../src/main/resources/db/migration/V2__index_traffic_log_tenant_endpoint.sql) adds a composite index on tenant and endpoint. Hibernate validates the schema on startup. [Traffic controller](../src/main/java/com/velocache/middleware/controller/TrafficController.java) · [History repository](../src/main/java/com/velocache/middleware/repository/TrafficLogRepository.java) · [Migration integration test](../src/test/java/com/velocache/middleware/FlywayMigrationIntegrationTest.java)

## Authenticated cache request sequence

```mermaid
sequenceDiagram
    participant Client
    participant Auth as JWT and traffic interceptor
    participant Quota as Rate limit interceptor
    participant Cache as Data controller and cache service
    participant Redis
    participant Origin as Simulated origin
    Client->>Auth: GET /api/data?endpoint=/api/data with Bearer JWT
    alt Authentication or authorization rejected
        Auth-->>Client: 401 for invalid or missing JWT, 403 for missing USER
    else Verified tenant with USER
        Auth->>Redis: Attempt observation by tenant and request URI
        Auth->>Quota: Continue with verified tenant
        Quota->>Redis: Check tenant and URI sliding window
        alt Quota exhausted
            Quota-->>Client: 429 with Retry-After
        else Admitted or limiter unavailable
            Quota->>Cache: Continue to the data controller
            Cache->>Redis: Read tenant and requested endpoint cache key
            alt Cache hit
                Redis-->>Cache: Cached value
                Cache-->>Client: 200 with cached value
            else Cache miss or Redis read failure
                alt Existing load in this JVM
                    Note over Cache: Wait for the shared future
                else Leader for this key
                    Cache->>Redis: Recheck for another writer's value
                    alt Still missing or Redis unavailable
                        Cache->>Origin: Fetch with a simulated 200 ms delay
                        Origin-->>Cache: Tenant-specific response
                        Cache->>Redis: Attempt write with jittered TTL
                    else Value now present
                        Redis-->>Cache: Use the cached value
                    end
                    Note over Cache: Complete the shared future
                end
                Cache-->>Client: 200 with the resolved value on success
            end
        end
    end
```

The JWT must have a verified HMAC signature, configured issuer and audience, a nonblank subject, exact tenant ID, issue and expiry times, and a roles array. Tenant API authentication and the exact `USER` check precede telemetry and quotas. Telemetry is attempted before admission, so observations can include requests that later receive `429`. Staff and public routes have separate admission rules. Staff routes require `X-Ops-Key`, and public tenant-specific routes constrain access to demo identities. [Interceptor order](../src/main/java/com/velocache/middleware/config/WebMvcConfig.java) · [JWT contract](../src/main/java/com/velocache/middleware/security/JwtUtil.java) · [Traffic interceptor](../src/main/java/com/velocache/middleware/interceptor/TrafficTrackingInterceptor.java) · [Tenant isolation tests](../src/test/java/com/velocache/middleware/TenantIsolationIntegrationTest.java)

The quota script uses Redis time and a sorted set to prune expired entries and admit or reject a request atomically. The default is 100 admissions per 60 seconds. Authenticated traffic, staff requests and public reads can proceed if the limiter is unavailable. Staff authorization still applies. The public `simulate` and `kill-redis` POST routes return `503` before acting when the limiter is unavailable. Dashboard reads that need unavailable Redis observations can also return `503`. Admission during failure is unreconciled, and a timeout can leave the outcome of a Redis mutation uncertain. Proxy and NAT clients may share an IP quota. [Quota script](../src/main/java/com/velocache/middleware/service/RedisSlidingWindowService.java) · [Failure policy](../src/main/java/com/velocache/middleware/interceptor/RateLimitInterceptor.java) · [Failure regression tests](../src/test/java/com/velocache/middleware/service/RateLimitFailureRegressionTest.java)

Cache-aside keys encode the exact tenant and endpoint separately. Each miss shares a future only with requests for the same key in the same JVM. Redis read or write failures can still leave the caller with the origin result. The shared TTL builder reduces the default 120 seconds by up to 10%, so keys written together can expire at different times. Warming and request loads can overlap across or within processes. [Data controller](../src/main/java/com/velocache/middleware/controller/DataController.java) · [Cache service](../src/main/java/com/velocache/middleware/service/CacheAsideService.java) · [Key and TTL builder](../src/main/java/com/velocache/middleware/service/CacheKeyBuilder.java) · [Single-flight tests](../src/test/java/com/velocache/middleware/service/CacheAsideServiceSingleFlightTest.java)

## Predictive warming pipeline

```mermaid
flowchart LR
    Traffic["Redis observations by tenant and request URI"] --> Export["Java exporter groups recent counts by epoch minute"]
    Export --> CSV["Shared v3 CSV with tenant and URI"]
    CSV --> Model["Python rhythm detector and trend fallback"]
    Model --> JSON["Shared v3 JSON with UTC timestamps"]
    JSON --> Gates{"Identity and freshness valid, high-confidence rhythm for /api/data, spike within next 60 seconds?"}
    Gates -->|"Yes, after claim and expiry recheck"| Warm["Fetch simulated origin response"]
    Warm --> Redis["Write tenant cache key with jittered TTL"]
    Gates -->|"No"| Skip["Skip warming"]
```

The observation writer prunes entries at or before the 15-minute cutoff and refreshes a 15-minute idle TTL. Java exports counts for populated epoch-minute buckets. The exporter and warmer use a 30-second fixed delay, and the worker waits 30 seconds between passes. The files encode and validate the tenant and URI identity and use atomic replacement for publication. A forecast needs at least five populated buckets for modeling. The high-confidence rhythm path extrapolates the gap between the last two burst starts. The linear trend fallback can emit a low-confidence prediction.

Java checks the file contract, filename identity and timestamp freshness. Generation and latest observation must be at most 15 minutes old. Warming requires `/api/data`, high confidence, the rhythm method and a spike strictly in the future and no more than 60 seconds away. A process-local claim avoids duplicate work for the same forecast, and the scheduler rechecks expiry before dispatch. A client requesting `endpoint=/api/data` can then receive that warmed key.

- [Redis observation writer](../src/main/java/com/velocache/middleware/service/TenantTrafficService.java) · [Export scheduler](../src/main/java/com/velocache/middleware/scheduler/TelemetryExportScheduler.java) · [CSV exporter](../src/main/java/com/velocache/middleware/service/TelemetryExportService.java)
- [Worker loop](../forecaster/run_forecaster_loop.py) · [Model](../forecaster/slidingWindowForecaster.py) · [File identity](../src/main/java/com/velocache/middleware/service/ForecastFileIdentity.java) · [Forecast contract](../src/main/java/com/velocache/middleware/service/ForecastContract.java) · [Warmer](../src/main/java/com/velocache/middleware/scheduler/CacheWarmingScheduler.java)
- [Forecast rollover tests](../forecaster/test_forecast_rollover.py) · [Forecast identity integration tests](../src/test/java/com/velocache/middleware/ForecastIdentityIntegrationTest.java) · [Warming tests](../src/test/java/com/velocache/middleware/service/CacheWarmingMetricsTest.java)

## Engineering trade-offs

A Redis cache can absorb repeated reads, but cache availability, key cardinality and origin fallback still affect load. Single-flight avoids distributed coordination at the cost of allowing duplicate loads across replicas. Warming shifts some origin work earlier and can increase total origin calls. The shared directory keeps the Java/Python handoff inspectable and depends on consistent mounts, atomic file replacement and bounded file retention. Missing observations, partially populated buckets and polling gaps can all affect forecast coverage.

Versioned cache and quota keys separate older and newer instances during rollout. This can temporarily increase origin load and reset quotas. Deployments with older token contracts need coordinated reissuance. Keep v3 readers and writers aligned during a cutover.

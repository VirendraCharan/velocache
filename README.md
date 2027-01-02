# VeloCache — Tenant-Aware Predictive Caching Middleware

[![CI](https://github.com/VirendraCharan/velocache/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/VirendraCharan/velocache/actions/workflows/ci.yml)
[![Java 21](https://img.shields.io/badge/Java-21-326CE5)](pom.xml)
[![Python 3.11](https://img.shields.io/badge/Python-3.11-3776AB)](forecaster/Dockerfile)

Cold caches can send many concurrent requests for the same key to the origin, creating a cache stampede. VeloCache is a student-built, AI-assisted backend engineering project that explores two ways to reduce that work: sharing a load among concurrent misses and warming the cache before recurring bursts. It uses synthetic traffic and a simulated origin that waits 200 ms.

## Implemented capabilities

- **Tenant-aware cache-aside.** Spring Boot serves Redis hits and loads misses from the simulated origin. Concurrent misses for the same tenant and endpoint share a load within one JVM. Downward TTL jitter spreads expirations.
- **Predictive warming.** A Python worker looks for repeating bursts in recent request counts. Spring validates fresh, high-confidence forecasts before writing eligible responses to Redis ahead of demand.
- **Explicit request history.** PostgreSQL 17 stores tenant-scoped history submitted through `POST /api/track`. Flyway manages the schema. Redis separately records observations for forecasting.
- **Authentication and quotas.** Protected tenant APIs verify a JWT and require the `USER` role. A Redis sliding window applies per-tenant and per-URI quotas on authenticated routes and per-address quotas on demo and staff routes. Confirmed exhaustion returns `429`.
- **Route-specific failure handling.** The cache path can serve the origin during Redis loss. Limiter failure allows authenticated traffic and eligible reads to proceed while public demo mutations return `503`. Staff access still requires an ops key.

## Architecture

Spring Boot handles requests and scheduled jobs. Redis serves the response cache, quotas and short-lived telemetry. PostgreSQL stores explicit history. Spring and the Python worker exchange CSV observations and UTC-stamped JSON forecasts through a shared directory. The React dashboard shows demo traffic, cache counters, forecasts and warming events.

![VeloCache public demo showing three traffic bursts, cache hit and miss counters, a forecast line, and a predictive warming marker](docs/assets/dashboard-rhythm.png)

*Local synthetic demonstration with the `demo-rhythm` tenant. The green dot marks an observed cache warm. The dashed line marks the next predicted burst.*

[System architecture, request sequence and warming pipeline](docs/architecture.md)

## Historical benchmark evidence

The December 2026 Phase 4 experiment ran at revision `6a1e5a3c56628d5001bb90fec51f55d5d7862914` using measurement protocol 2 and the earlier minute-of-day forecaster. Nine official runs compared cache-disabled, cache-aside and predictive warming, with three runs per mode in rotated order. All **18,630 workload requests** succeeded, including **7,452 training** and **11,178 measured** requests. Separately, 88 setup token requests failed before all nine runs obtained their tokens.

| Measured result | Cache-aside | Predictive warming |
| --- | ---: | ---: |
| Median run burst-entry P99 | 215.156 ms | 14.414 ms |
| Median run total origin calls | 22 | 26 |

The comparison between the two P99 medians gives an **approximately 93.3% reduction**. The median of the three round-paired P99 reductions was **92.7%**, and the median paired increase in total origin calls was **21.7%**. Each run's burst-entry P99 was the maximum of 90 observations from the first ten seconds of its measured bursts. The results describe one laptop, three synthetic tenants and a simulated 200 ms origin. Phase 5 did not repeat the performance benchmark.

![Paired Phase 4 charts comparing burst-entry P99 latency and total origin calls for cache-aside and predictive warming across three rounds](docs/assets/benchmark-comparison.svg)

*Historical Phase 4 results from the measured windows. Predictive warming used more origin calls in every pair. The burst-entry P99 difference was small in round 1 and larger in rounds 2 and 3.*

The earlier PostgreSQL index experiment improved 23 of 24 query cases and slowed a frequent-match case. The November 2026 HTTP experiment predates the PostgreSQL cutover and used a different synthetic workload.

- [Phase 4 report, individual runs and offline verification](benchmarks/results/phase-4/p4-20261230T182408Z-6a1e5a3c-96852ca66186/README.md)
- [Earlier results and PostgreSQL reproduction steps](docs/operational-acceptance.md#earlier-benchmarks)

## Operational acceptance

On **2 January 2027**, the Phase 5 revision passed **242/242 distinct regression executions**, **14/14 operational checks** and **3/3 Dockerfile builds**. The isolated local run exercised PostgreSQL recovery, same-process Redis reconnection, JWT continuity across an application restart, worker restart and an end-to-end predictive warm from synthetic observations.

[Acceptance revision, results and limits](docs/operational-acceptance.md)

## Quickstart

From a fresh clone, use Docker with Compose and BuildKit. Copy [`.env.example`](.env.example) to `.env` and fill in the four required values. Compose requires `MYSQL_PASSWORD` even when the legacy MySQL service stays stopped.

```sh
docker compose config --quiet
docker compose up -d --build postgres redis app forecaster dashboard
docker compose ps
```

Open the [local dashboard](http://localhost:5173). Check [application liveness](http://localhost:8080/api/health) and [aggregate dependency health](http://localhost:8080/actuator/health). The base configuration publishes HTTP ports 8080 and 5173 without restricting the host interface. Use it on an isolated development host or follow the [loopback setup](docs/local-development.md#restrict-access-to-the-local-machine).

## Technical documentation

- [Architecture and source references](docs/architecture.md)
- [Local setup, authenticated smoke request, tests and shutdown](docs/local-development.md)
- [Operational acceptance and historical benchmark context](docs/operational-acceptance.md)
- [Dashboard development](dashboard/README.md)

## Repository structure

| Path | Contents |
| --- | --- |
| [`src/main/`](src/main/) | Spring Boot API, services, configuration and Flyway migrations |
| [`src/test/`](src/test/) | Java regression and Testcontainers integration tests |
| [`forecaster/`](forecaster/) | Python forecast worker and its tests |
| [`dashboard/`](dashboard/) | React and Vite demo and staff views |
| [`simulator/`](simulator/) | Synthetic clients and benchmark tooling |
| [`benchmarks/`](benchmarks/) | Historical evidence, workload definitions and offline verification |
| [`.github/workflows/ci.yml`](.github/workflows/ci.yml) | Java and Python CI |

## Known limitations

- The origin and workload are simulated. [P3 verified the public dashboard against a local API](docs/operational-acceptance.md#p3-browser-verification). Staff browser access and public deployment remain unverified.
- Single-flight and warming deduplication are process-local. Warming can race a request load and adds proactive origin work. The rhythm detector depends on recurring patterns and populated minute buckets. General forecast accuracy is unmeasured.
- Redis durability after abrupt loss, recreation or failover is unverified. A PostgreSQL outage produced an HTTP `500` after roughly 30 seconds in the isolated acceptance.
- Telemetry stores one Redis member per observation, active traffic consumes memory, and disk forecast/export files can outlive Redis expiry. Cardinality and disk retention need explicit limits.
- JWT signing uses a single verification key with no overlapping rotation or individual token revocation.

## Development attribution

I built VeloCache as a student engineering project with AI assistance in implementation, testing, debugging and documentation.

## License

Project-owned VeloCache material is licensed under the [MIT License](LICENSE). Third-party components retain their respective terms. See [Third-party notices](THIRD_PARTY_NOTICES.md) for the Maven Wrapper and the source-only release scope.

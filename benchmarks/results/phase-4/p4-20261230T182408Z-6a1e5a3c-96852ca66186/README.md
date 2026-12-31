# VeloCache Phase 4 — Cache-aside and predictive warming

30 December 2026 · [Benchmark harness](../../../phase4/README.md) · [Run results](df9a40b504364b8b92ebb9b7ada42713/comparison.json) · [Audit data](audit-summary.json)

## What changed when the cache was warmed before a burst?

Cache-aside reduced overall P50 by **96.2973%**, P95 by **94.1882%** and total origin calls by **98.2287%** compared with bypassing the cache. Predictive warming reduced overall P95 by **94.4487%** compared with bypass.

The extra benefit of warming was clearest in the first ten seconds of each measured burst. Compared with cache-aside, burst-entry P95 fell **10.1052%** and P99 fell **92.6694%**. Overall P50 rose **2.4275%** and total origin calls rose **21.7391%**. These are medians of three within-round changes.

**Burst-entry P99 is the maximum of 90 observations per run.** Nearest rank selects observation 90 because ceil(0.99 × 90) = 90. A single slow response can move this figure sharply. Cache-aside already achieved 14.276 ms in round 1, then recorded 215.902 and 215.156 ms. The predictive values were 13.297, 15.827 and 14.414 ms.

## Experiment and environment

- Experiment `p4-20261230T182408Z-6a1e5a3c-96852ca66186`, protocol 2, full plan at clean source revision `6a1e5a3c56628d5001bb90fec51f55d5d7862914`.
- One Windows laptop with a 13th Gen Intel Core i5-1340P. Docker Engine 29.7.2, Compose 5.5.1, 16 Docker CPUs and 7,083,819,008 bytes of Docker memory. The preparation and corrected pilot contracts recorded 7,083,814,912 bytes. That 4,096-byte difference was the only contract difference. Its cause is unknown.
- The [manifest](df9a40b504364b8b92ebb9b7ada42713/manifest.json) records the workload, software versions, six Linux/amd64 image IDs, resource limits and contract fingerprint. The private audit matched the application and forecaster revision labels to the source commit and verified 76 frozen source hashes.
- Each attempt used a separate internal Docker network, three project-owned local volumes and fresh tenant identities. The audit matched 54 distinct container IDs and found no published host ports. JVM heap settings were 512–768 MiB.

| Service | CPU limit | Memory limit (MiB) |
|---|---:|---:|
| Spring Boot application | 2 | 1,536 |
| PostgreSQL 17 | 1 | 512 |
| Redis 7 | 0.5 | 256 |
| Python forecaster | 1 | 1,024 |
| Collector | 0.5 | 256 |
| k6 1.2.3 | 1 | 768 |
| Total | 6 | 4,352 |

## Workload and validation

Three synchronized synthetic tenants each requested one endpoint, `/api/data`. The simulated origin waited 200 ms. Both caching strategies used the standard 120-second TTL with the implementation's existing jitter. Forecasting ran in every mode. Only predictive mode enabled scheduled warming.

Each 300-second cycle had 120 seconds at 6 requests/minute per tenant, 120 seconds at 60/minute and 60 seconds at 6/minute. k6 scheduled arrivals independently of response time. The first two cycles trained the forecaster for 600 seconds. The next three measured 900 seconds. The average offered load was 1.38 requests/s, rising to 3 requests/s across tenants during bursts. Successful measured throughput was 1.38 requests/s in every run.

All nine first attempts were valid. The order rotated so each strategy ran first, second and third once. **D** means cache-disabled, **A** cache-aside and **P** predictive warming. Times are UTC. Each run link opens its normalized request array. Setup failures count token transport errors, and skew columns show the maximum signed start offset in milliseconds.

| Run | Start | Setup POSTs | Setup failures | Suppressed | Training skew | Measured skew | Drain (ms) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| [R1-D](df9a40b504364b8b92ebb9b7ada42713/attempt-0001-ce8e7ccca9e74fc793f0b17e1464f0fe.json) | 18:28 | 13 | 10 | 33 | +12 | +15 | 0 |
| [R1-A](df9a40b504364b8b92ebb9b7ada42713/attempt-0001-48a50fbfc5e04765b79432b46d1993f5.json) | 18:55 | 13 | 10 | 27 | +9 | +6 | 0 |
| [R1-P](df9a40b504364b8b92ebb9b7ada42713/attempt-0001-231c13bb12ec4344b2f3b79cf654b278.json) | 19:22 | 13 | 10 | 30 | +7 | +16 | 0 |
| [R2-A](df9a40b504364b8b92ebb9b7ada42713/attempt-0001-a8a28750d8314ce8b48449260fcf1f57.json) | 19:49 | 13 | 10 | 31 | +4 | +23 | 0 |
| [R2-P](df9a40b504364b8b92ebb9b7ada42713/attempt-0001-e02de783c1e14cecabe2828401e5d7ca.json) | 20:16 | 12 | 9 | 31 | +8 | +11 | 0 |
| [R2-D](df9a40b504364b8b92ebb9b7ada42713/attempt-0001-55f9f5acf2cf49248b10fe58a06cab71.json) | 20:43 | 13 | 10 | 29 | +4 | +7 | 0 |
| [R3-P](df9a40b504364b8b92ebb9b7ada42713/attempt-0001-12231b2628534773b34047ee474758f0.json) | 21:10 | 13 | 10 | 35 | +12 | +6 | 0 |
| [R3-D](df9a40b504364b8b92ebb9b7ada42713/attempt-0001-97a7d811bbdf4079931d16c515f7c4c4.json) | 21:37 | 12 | 9 | 33 | +3 | +9 | 0 |
| [R3-A](df9a40b504364b8b92ebb9b7ada42713/attempt-0001-baadb38d9a28422bb6b28c79255e3118.json) | 22:04 | 13 | 10 | 26 | +3 | +14 | 0 |

- Setup made 115 token requests. **88 failed** before workload execution, with 37 k6 code 1100 and 51 code 1212 observations. All nine runs acquired three tokens each. Setup is excluded from workload percentiles.
- Each tenant delivered 276 training and 414 measured requests per run. All **18,630 workload requests succeeded**, comprising 7,452 training and 11,178 measured requests. Of the measured requests, 810 fell in burst entry. No workload HTTP errors, transport failures, 429s, incorrect body assertions, dropped iterations, missing, duplicate or unexpected arrivals were observed.
- k6 suppressed 275 valid scenario-endpoint invocations before HTTP. All matched the planned iteration immediately after a segment's budget. Signed start skew ranged from 0 to +23 ms against a 1,000 ms limit. No request crossed the five-second timeout. The maximum recorded wall time was 476 ms. Drain beyond the workload window was zero against a ten-second allowance.
- The private audit verified 153 of 153 original receipt entries, reconciled raw HTTP observations and checked all 81 latency values. Tenant correctness relies on the generator's recorded body comparison. The normalized files omit response bodies and setup traffic.

## Individual results

Latency is the k6 request duration in milliseconds. Sort successful observations within each run and population and select the one-based rank ceil(n × percentile / 100). The measurement window starts at scheduled second 600. Burst entry covers slots 720–729, 1020–1029 and 1320–1329 inclusive. Each run has 828 training, 1,242 measured and 90 burst-entry observations.

### Training

| Run | P50 | P95 | P99 | Hits | Misses | Hit rate | Request / total calls |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| R1-D | 210.556 | 218.512 | 235.362 | 0 | 828 | N/A | 828 |
| R1-A | 10.786 | 22.503 | 218.078 | 810 | 18 | 97.826% | 18 |
| R1-P | 11.032 | 23.029 | 215.384 | 810 | 18 | 97.826% | 18 |
| R2-A | 11.113 | 20.860 | 216.803 | 811 | 17 | 97.947% | 17 |
| R2-P | 11.113 | 25.142 | 218.510 | 811 | 17 | 97.947% | 17 |
| R2-D | 211.796 | 221.113 | 233.553 | 0 | 828 | N/A | 828 |
| R3-P | 11.167 | 22.725 | 215.278 | 812 | 16 | 98.068% | 16 |
| R3-D | 210.782 | 219.043 | 233.398 | 0 | 828 | N/A | 828 |
| R3-A | 11.010 | 20.836 | 216.431 | 812 | 16 | 98.068% | 16 |

There were no proactive calls or warming writes in training. Each training miss corresponded to one request-triggered call in these observations. Bypass records a miss for every request, so its cache hit rate is unavailable.

### Measured latency

| Run | Successes | Overall P50 | P95 | P99 | Burst P50 | Burst P95 | Burst P99 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| R1-D | 1242 | 208.370 | 211.986 | 214.857 | 208.683 | 212.298 | 219.696 |
| R1-A | 1242 | 7.715 | 13.379 | 210.233 | 7.611 | 11.380 | 14.276 |
| R1-P | 1242 | 7.969 | 11.768 | 209.475 | 7.956 | 10.230 | 13.297 |
| R2-A | 1242 | 7.573 | 12.287 | 211.517 | 7.954 | 12.902 | 215.902 |
| R2-P | 1242 | 7.757 | 11.638 | 209.132 | 7.501 | 10.215 | 15.827 |
| R2-D | 1242 | 208.091 | 211.412 | 215.091 | 208.273 | 212.235 | 214.405 |
| R3-P | 1242 | 7.698 | 12.560 | 210.895 | 8.105 | 11.465 | 14.414 |
| R3-D | 1242 | 207.957 | 211.026 | 214.035 | 208.279 | 211.935 | 215.835 |
| R3-A | 1242 | 7.781 | 12.144 | 210.695 | 8.321 | 12.040 | 215.156 |

### Measured counters

| Run | Hits | Misses | Hit rate | Request calls | Proactive calls | Total calls | Writes | Errors / drops |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| R1-D | 0 | 1242 | N/A | 1242 | 0 | 1242 | 0 | 0 / 0 |
| R1-A | 1221 | 21 | 98.309% | 21 | 0 | 21 | 0 | 0 / 0 |
| R1-P | 1225 | 17 | 98.631% | 17 | 9 | 26 | 9 | 0 / 0 |
| R2-A | 1220 | 22 | 98.229% | 22 | 0 | 22 | 0 | 0 / 0 |
| R2-P | 1225 | 17 | 98.631% | 17 | 9 | 26 | 9 | 0 / 0 |
| R2-D | 0 | 1242 | N/A | 1242 | 0 | 1242 | 0 | 0 / 0 |
| R3-P | 1223 | 19 | 98.470% | 19 | 9 | 28 | 9 | 0 / 0 |
| R3-D | 0 | 1242 | N/A | 1242 | 0 | 1242 | 0 | 0 / 0 |
| R3-A | 1219 | 23 | 98.148% | 23 | 0 | 23 | 0 | 0 / 0 |

The collector compared two stable reads near second 597 and two after second 1500. Training uses fresh-process zero to baseline, then measurement uses final minus baseline for each tenant. All 27 tenant-run pairs reconciled. All origin attempts succeeded, all warming attempts produced acknowledged writes and no work was in flight at the boundaries. Intermediate snapshots observed 21 in-flight bypass calls during active traffic. Separately sampled counters cannot guarantee atomicity.

## Three-run summaries

Each cell gives the median [minimum–maximum] of run-level values. Percentiles were never pooled. The full summaries, including rates and failure counts, are in [audit-summary.json](audit-summary.json).

### Training

| Metric | Disabled | Cache-aside | Predictive |
| --- | ---: | ---: | ---: |
| P50 (ms) | 210.782 [210.556–211.796] | 11.010 [10.786–11.113] | 11.113 [11.032–11.167] |
| P95 (ms) | 219.043 [218.512–221.113] | 20.860 [20.836–22.503] | 23.029 [22.725–25.142] |
| P99 (ms) | 233.553 [233.398–235.362] | 216.803 [216.431–218.078] | 215.384 [215.278–218.510] |
| Hits | 0 [0–0] | 811 [810–812] | 811 [810–812] |
| Misses | 828 [828–828] | 17 [16–18] | 17 [16–18] |
| Hit rate | N/A | 97.947% [97.826%–98.068%] | 97.947% [97.826%–98.068%] |
| Total calls | 828 [828–828] | 17 [16–18] | 17 [16–18] |

### Measurement

| Metric | Disabled | Cache-aside | Predictive |
| --- | ---: | ---: | ---: |
| P50 (ms) | 208.091 [207.957–208.370] | 7.715 [7.573–7.781] | 7.757 [7.698–7.969] |
| P95 (ms) | 211.412 [211.026–211.986] | 12.287 [12.144–13.379] | 11.768 [11.638–12.560] |
| P99 (ms) | 214.857 [214.035–215.091] | 210.695 [210.233–211.517] | 209.475 [209.132–210.895] |
| Hits | 0 [0–0] | 1220 [1219–1221] | 1225 [1223–1225] |
| Misses | 1242 [1242–1242] | 22 [21–23] | 17 [17–19] |
| Hit rate | N/A | 98.229% [98.148%–98.309%] | 98.631% [98.470%–98.631%] |
| Request calls | 1242 [1242–1242] | 22 [21–23] | 17 [17–19] |
| Proactive calls | 0 [0–0] | 0 [0–0] | 9 [9–9] |
| Total calls | 1242 [1242–1242] | 22 [21–23] | 26 [26–28] |
| Writes | 0 [0–0] | 0 [0–0] | 9 [9–9] |
| Max skew (ms) | 9 [7–15] | 14 [6–23] | 11 [6–16] |
| Drain (ms) | 0 [0–0] | 0 [0–0] | 0 [0–0] |

### Measured burst entry

| Metric | Disabled | Cache-aside | Predictive |
| --- | ---: | ---: | ---: |
| P50 (ms) | 208.279 [208.273–208.683] | 7.954 [7.611–8.321] | 7.956 [7.501–8.105] |
| P95 (ms) | 212.235 [211.935–212.298] | 12.040 [11.380–12.902] | 10.230 [10.215–11.465] |
| P99 (ms) | 215.835 [214.405–219.696] | 215.156 [14.276–215.902] | 14.414 [13.297–15.827] |

## Round-paired changes

For each round, compute 100 × (candidate − baseline) / baseline from full-precision values. Take the median of those three changes before rounding. Negative latency or call changes mean reductions. Hit rates use candidate minus baseline in percentage points (pp). Unavailable rates and relative changes with zero denominators remain unavailable.

### Cache-aside versus disabled

| Measured metric | Round 1 | Round 2 | Round 3 | Paired median |
| --- | ---: | ---: | ---: | ---: |
| Overall P50 | -96.2973% | -96.3606% | -96.2584% | -96.2973% |
| Overall P95 | -93.6889% | -94.1882% | -94.2453% | -94.1882% |
| Overall P99 | -2.1521% | -1.6617% | -1.5608% | -1.6617% |
| Burst P50 | -96.3529% | -96.1812% | -96.0047% | -96.1812% |
| Burst P95 | -94.6396% | -93.9210% | -94.3189% | -94.3189% |
| Burst P99 | -93.5017% | +0.6983% | -0.3143% | -0.3143% |
| Request calls | -98.3092% | -98.2287% | -98.1481% | -98.2287% |
| Total calls | -98.3092% | -98.2287% | -98.1481% | -98.2287% |
| Hit rate | N/A | N/A | N/A | N/A |

### Predictive versus disabled

| Measured metric | Round 1 | Round 2 | Round 3 | Paired median |
| --- | ---: | ---: | ---: | ---: |
| Overall P50 | -96.1757% | -96.2722% | -96.2983% | -96.2722% |
| Overall P95 | -94.4487% | -94.4953% | -94.0483% | -94.4487% |
| Overall P99 | -2.5046% | -2.7705% | -1.4672% | -2.5046% |
| Burst P50 | -96.1875% | -96.3985% | -96.1086% | -96.1875% |
| Burst P95 | -95.1813% | -95.1868% | -94.5902% | -95.1813% |
| Burst P99 | -93.9476% | -92.6182% | -93.3216% | -93.3216% |
| Request calls | -98.6312% | -98.6312% | -98.4702% | -98.6312% |
| Total calls | -97.9066% | -97.9066% | -97.7456% | -97.9066% |
| Hit rate | N/A | N/A | N/A | N/A |

### Predictive versus cache-aside

| Measured metric | Round 1 | Round 2 | Round 3 | Paired median |
| --- | ---: | ---: | ---: | ---: |
| Overall P50 | +3.2851% | +2.4275% | -1.0651% | +2.4275% |
| Overall P95 | -12.0396% | -5.2837% | +3.4227% | -5.2837% |
| Overall P99 | -0.3603% | -1.1275% | +0.0951% | -0.3603% |
| Burst P50 | +4.5364% | -5.6912% | -2.5993% | -2.5993% |
| Burst P95 | -10.1052% | -20.8227% | -4.7769% | -10.1052% |
| Burst P99 | -6.8622% | -92.6694% | -93.3005% | -92.6694% |
| Request calls | -19.0476% | -22.7273% | -17.3913% | -19.0476% |
| Total calls | +23.8095% | +18.1818% | +21.7391% | +21.7391% |
| Hit rate | +0.3221 pp | +0.4026 pp | +0.3221 pp | +0.3221 pp |

## Warming activity and trade-offs

The collector observed high-confidence rhythm forecasts for each measured burst in predictive mode. The audit matched the forecast, tenant, endpoint and a predicted warming event 30–60 seconds before the spike, then checked for an acknowledged write between cycle offsets +57 and +118 seconds. There were **27 matches and 27 successful writes in 27 eligible tenant/burst opportunities**, nine per predictive run.

| Round | Aside diagnostic misses | Predictive diagnostic misses | Aside request calls | Predictive request calls | Predictive proactive calls | Extra total calls |
|---|---:|---:|---:|---:|---:|---:|
| 1 | 0 | 0 | 21 | 17 | 9 | +5 |
| 2 | 1 | 0 | 22 | 17 | 9 | +4 |
| 3 | 3 | 0 | 23 | 19 | 9 | +5 |

Diagnostic misses cover snapshots at +118 and +131 seconds. The call columns cover the full measured window. The diagnostic interval is wider than the ten-second burst-entry latency sample. Event times have one-second resolution. A cache hit alone cannot identify which write supplied it.

Predictive warming was associated with 13 fewer request-triggered origin calls, while executing 27 proactive origin fetches and producing 14 additional total origin calls across the three measured repetitions. Request calls fell from 66 to 53, while total calls rose from 66 to 80. The median paired changes were −19.0476% and +21.7391% respectively. Hit rate increased by 0.3221 percentage points.

Burst-entry P95 and P99 improved in all three predictive rounds against cache-aside. Burst P50 worsened in round 1. Overall P50 worsened in rounds 1 and 2. Overall P95 and P99 fell by median paired changes of 5.2837% and 0.3603%, but both worsened in round 3. Occasional origin delays remained visible in overall P99. Cache-aside burst P99 also exceeded disabled in round 2. Warming increased total origin activity in every round.

## Limits of the evidence

The terminal snapshots showed successful collector and k6 exits and four running services per project. The audit observed zero restarts and zero OOM flags. Retained application and forecaster containers later showed exit codes 143 and 137 after measurement. The exact termination causes are unconfirmed. Stopped PostgreSQL and Redis containers showed unhealthy status although all 90 retained recent probes succeeded. These snapshots cannot establish continuous service health. k6 finished 78–132 ms before the nominal end, after the final scheduled data slot at second 1490.

One laptop, three repetitions, a repeated periodic pattern, one key per tenant and a simulated delay limit generalization. The run order helps distribute timing effects but does not eliminate host contention. These descriptive results do not establish statistical significance, maximum throughput, production scalability, universal improvements or guaranteed origin-cost savings.

## Verify or reproduce

From the repository root with Python 3.11 or later, run the [offline verifier](../../../phase4/publication/verify_results.py) against this package.

```sh
python -B benchmarks/phase4/publication/verify_results.py benchmarks/results/phase-4/p4-20261230T182408Z-6a1e5a3c-96852ca66186
```

The verifier reconstructs the schedule from the frozen public manifest and recalculates request distributions, percentiles, counter deltas, timing matches, ranges and paired changes. The [comparison file](df9a40b504364b8b92ebb9b7ada42713/comparison.json) contains all nine run summaries. The [supplement](audit-summary.json) adds baseline and final values, relative forecast and event times, setup counts and extended comparisons.

The [export inventory](df9a40b504364b8b92ebb9b7ada42713/checksums.json) covers 11 files. The [publication inventory](publication-checksums.json) covers all 12 original export files plus the supplement. SHA-256 detects byte changes against a trusted inventory. It cannot prove authenticity. Original k6 streams, service logs and full receipts remain private. The 153 private receipt checks, historical runtime observations and setup counts are audit attestations. Public readers can check their reported consistency but cannot repeat the original private inspections from these files alone.

To repeat the experiment separately, use the recorded clean source revision, [workload](../../../phase4/workload.json) and [harness instructions](../../../phase4/README.md). Match the six image IDs and limits, run preflight, then create a fresh pilot and a fresh full plan after the documented reviews. Use new isolated resources and retain every outcome. Never reuse the archived experiment ID for a new run.

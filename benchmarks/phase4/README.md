# Phase 4 measurement harness

The [December 2026 report](../results/phase-4/p4-20261230T182408Z-6a1e5a3c-96852ca66186/README.md) covers the completed nine-run experiment. Obtain separate approval before new image preparation, infrastructure creation or load generation.

The published runs used the previous forecast implementation and measurement protocol 2. For new experiments, the executable harness uses protocol 3 and reads v3 forecast JSON with explicit UTC timestamps. Use the original harness to replay a protocol 2 experiment and the historical verifier below to check the publication. New runs still avoid UTC midnight because warming events carry time-of-day labels.

## Verify the published results offline

From the repository root, use Python 3.11 or later. This command reads only the published package. It needs no Docker, private evidence, credentials, network or third-party packages.

```sh
python -B benchmarks/phase4/publication/verify_results.py benchmarks/results/phase-4/p4-20261230T182408Z-6a1e5a3c-96852ca66186
```

The [verifier](publication/verify_results.py) checks the 11 export and 13 publication checksum entries, reconstructs the schedule, recalculates 81 nearest-rank percentiles and checks tenant counters, activation records, ranges and paired changes. Keep the generated JSON bytes intact. SHA-256 detects changes relative to a trusted inventory but cannot authenticate its author.

The public files contain normalized requests, selected counters and relative event times. Setup counts, original receipt validation, service observations and response checks rely on the original collection and private audit. Public verification cannot establish continuous service health or identify which write supplied any particular hit. The private preparation switches are unnecessary for readers. Running the export command below creates another output directory and is separate from verification.

## Offline checks

From D:\VeloCache in Windows PowerShell, use Python 3.11 or later. The harness uses the standard library. Run the Java and two historical Python suites separately as described in AGENTS.md.

```powershell
# Measurement harness
python -B -m unittest discover -s benchmarks/phase4 -p "test*.py" -v

# Scheduling
python -B -m unittest discover -s benchmarks/phase4/scheduling -p "test*.py" -v

# Publication verifier (disposable fixtures using the repository workload)
python -B -m unittest discover -s benchmarks/phase4/publication -p "test*.py" -v

# JavaScript workload syntax and regression tests
Get-Content benchmarks/phase4/workload.js -Raw | node --input-type=module --check
node --check benchmarks/phase4/test_workload.js
node --experimental-vm-modules --test benchmarks/phase4/test_workload.js
```

The Node tests load the production workload module with mocked k6 APIs, clock and HTTP. Use a Node version with the test runner and VM modules. These tests cannot establish live scheduling, resource enforcement, startup timing, bind permissions, power-loss recovery or forecast production.

## Windows 11 preflight for a future approved session

Use Docker Desktop with local Linux containers, Compose v2, a local NTFS workspace and evidence disk, Python 3.11+, Git, Java 21 and a trusted image inventory. Avoid remote Docker contexts. Do not grant an untrusted account access to Docker, the raw evidence or image configuration. The host here is an i5-1340P laptop with 16 GB RAM and a 512 GB SSD. Verify current conditions.

```powershell
$Harness = '.\benchmarks\phase4\run_experiment.py'
$Images = 'D:\VeloCache-Benchmarks\vc4-images.json'
.\benchmarks\phase4\preflight.ps1
# After approved image preparation
.\benchmarks\phase4\preflight.ps1 -Images $Images
```

The inventory reads AC and battery status, the active power scheme, sleep, hibernate and display values, available sleep states, CPU, RAM, disk space, local listeners, application resources, Docker capacity and optional local image IDs. It makes no power or Docker configuration changes.

1. Check that AC is online and charging is stable. Keep the lid open on a ventilated hard surface. The requested AC standby and hibernate values are zero and the display timeout is 300 seconds (0x12c). Verify the active scheme. Display blanking alone does not establish continued execution. Lid policy, Modern Standby, battery transitions and update restarts can still interrupt work. No temperature sensor is assumed.
2. Check Windows Update for pending restarts. Use an uninterrupted period and avoid other CPU, disk or memory intensive tasks. If an application is already running, leave its resources intact and defer measurements if competing load would interfere.
3. Confirm local Linux engine allocation and headroom for 6 CPU limits and 4,352 MiB of memory limits in total. Limits do not reserve resources. Check free SSD space on D: and the Docker disk location. Reserve at least 1 GiB for raw files and provisionally 5–10 GiB for images and disposable state. Docker system df shows consumption. In Docker Desktop read the disk image usage and maximum size and subtract used from maximum, then check free space on the containing Windows drive. If uncertain, stop before provisioning. Recheck as retained volumes accumulate.
4. Inspect existing container, network and volume names. The benchmark publishes no ports. Occupied host ports 8080, 5173, 5432 and 6379 must never be freed for this harness. Check file sharing for the repository scripts and new evidence paths on D:. Do not use an evidence directory shared through cloud synchronization.
5. Confirm the approved k6 image is present locally and matches the engine architecture. No host k6 installation is necessary. Inspecting a tag does not verify execution. Check the pinned version supports the arrival executor, custom trend tags, JSON output, test abort and setup timing. Confirm the app and worker images were built from the approved source, using the existing Dockerfiles, with the OCI label org.opencontainers.image.revision set to the full application HEAD. Do not reuse a stale image for a dirty build. Prefer a reviewed clean revision. Record source and local build provenance privately.
6. **Before a long run**, perform a separately approved short unattended continuity and recovery drill. Use a disposable, clearly labelled rehearsal, observe a display-off interval on AC and verify continuous heartbeat timestamps. Interrupt the host orchestrator in a separate rehearsal, inventory residual containers, verify the OS lock releases and interrupted evidence remains, then review recovery with the mentor. A rehearsal is never a measured repetition. The harness has no shortened performance mode. Stop a rehearsal before the first complete measurement window and use a fresh pilot ID. Do not deliberately cut power.

## Image selection and isolation

Prepare a private JSON file outside the repository following images.example.json. Replace all placeholders with approved local tags or digests. Use PostgreSQL 17, Redis 7 Alpine, Python 3.11 slim with the default Python command available, the existing worker and application builds, and a pinned Grafana k6 version. Local image IDs are frozen at initialization and checked at creation. No image acquisition, builds or dependency installation are performed by the harness.

Only the orchestrator should invoke compose.benchmark.yml. It supplies a random vc4 project per attempt, an internal network, three project-owned volumes, no fixed container names, no external resources and no host ports. The app and worker share the forecast volume at `/app/forecaster/v3`. The collector reads that volume at `/forecast` through a read-only mount. Harness source mounts are read-only. Each client can write only its own fresh evidence subdirectory on the host. The main Compose files, MySQL and dashboard are excluded.

Resource limits in CPUs and MiB are app 2/1536, PostgreSQL 1/512, Redis 0.5/256, worker 1/1024, collector 0.5/256 and k6 1/768. JVM heap is 512–768 MiB. The application uses dev token issuance, ephemeral secrets, three unique allow-listed tenants, demo traffic off and the standard 120-second TTL with existing jitter. The local Docker administrator can inspect environment variables. Never publish container inspection output, environment dumps, raw logs or token responses.

## Approved future commands

Use the same shell variables defined above. Store the exact ID printed by init. Initialization inspects local image metadata and writes a fresh experiment manifest. It does not create services. Execution commands require explicit approval and the --approved flag.

```powershell
# Future pilot, after the readiness drill
$Pilot = python $Harness init --kind pilot --images $Images
python $Harness status $Pilot
python $Harness run $Pilot --approved

# Future official plan, only after reviewed pilot acceptance
$Full = python $Harness init --kind full --images $Images
python $Harness run $Full --approved
```

Alternatively run the next slot independently. Use the approved order to preserve the rotation. The following examples are alternatives to starting the entire plan.

```powershell
python $Harness one $Full --slot r1-cache-disabled --approved
python $Harness status $Full
python $Harness resume $Full --approved
# After reviewing the retained failure and residual resources, use its exact attempt ID
python $Harness one $Full --slot r1-cache-aside --retry 'attempt-0001-REPLACE_WITH_EXACT_SUFFIX' --approved
python $Harness resume $Full --approved
```

A pilot has one round. The full plan rotates disabled, cache-aside, predictive in round 1, cache-aside, predictive, disabled in round 2 and predictive, disabled, cache-aside in round 3. A run starts only on a fresh plan. Resume skips verified valid slots and runs pending slots. Invalid, interrupted and corrupt attempts block their slot until an explicit retry names the latest failed ID. Never retry a valid unfavorable observation. Document out-of-order runs. Do not combine a pilot and an official plan.

## Recovery and cleanup

The lock file is persistent. An exclusive OS byte-range lock on Windows or flock on Unix belongs to the live process. A leftover file alone does not prevent recovery. Never delete a live lock. Status can read a live plan. Concurrent execution of the same plan is refused. Run only one experiment at a time on this laptop.

Each attempt has an independently generated ID, project, tenants, credentials and fresh state. The attempt journal records allocation, provisioning, startup, training, measurement, validation and terminal outcome. A receipt is written only after required artifacts and analysis are available. Status recomputes checksums, sample agreement and validation. A missing receipt after an abrupt interruption cannot count as a valid run. An invalid attempt can have an integrity receipt. Completed slots require valid evidence and a passing result.

After sleep, power loss, a restart or a failed command, inspect status and the private manifest first. Read the last state, collect available diagnostics without exporting credentials and compare resource ownership. A stopped host process can leave its isolated clients running. The CLI checks for active containers from earlier attempts in the same experiment. Check other experiments manually before starting. Normal finalization stops only exact newly created IDs and leaves containers, volumes, networks and evidence intact. No cleanup command runs automatically after a crash.

Completed attempts require ownership.json with the attempt ID, project and six unique full container IDs keyed by service under `containers`. Replay compares them with the manifest, attempt directory and final inspection in runtime.json. Provisioning separately verifies image IDs, Compose and attempt labels, the internal network and three volumes. Offline verification cannot establish current Docker ownership. Reinspect before any cleanup.

For manual cleanup, obtain separate approval. Compare the exact project in the attempt manifest, ownership.json container IDs, vc4.attempt and Compose project labels, service names, image IDs and mount targets. Check the project-specific isolated network and pg, rd and forecast volumes for attached containers. If ownership is incomplete or ambiguous, leave the resources intact and investigate. Stop only verified attempt clients and services. After all evidence is retained and checked, the owner may separately retire just those verified disposable resources. Never use broad project teardown, wildcard deletion, Redis flushing or Docker pruning. Do not touch application, backup, rollback or historical resources.

Resume starts a new complete 25-minute repetition for an approved failed slot. It never stitches together two partial windows. Seven valid repetitions remain seven. Source hashes, commit, dirty flag, image IDs, workload, protocol, CPU and memory settings and software versions must agree before resuming. A changed contract requires a separate experiment. Even unrelated changes to the clean/dirty flag can block resume. Keep exports until the end unless prepared to reconcile provenance.

The sorted SHA-256 input inventory covers both Dockerfiles and both .dockerignore files, the POM, worker inputs, harness code and data definitions, and tracked and non-ignored untracked files under src. Maven compiles test sources even with `-DskipTests`. Keep private application.properties out of the build and inventory. Use a clean revision and keep generated data outside the source tree.

## Workload and acceptance

Protocol 2 requires the originating k6 scenario, tenant index, zero-based iteration, scheduled slot and observed start and end in every data sample. Replay checks the complete identity against the planned segment. Protocol 1 experiments require their original harness revision for offline review. Keep the original evidence intact and initialize a fresh experiment for a changed contract.

Each scenario admits indices below its duration times its per-minute rate divided by 60. The index equal to that budget emits a separate `vc4_suppressed` endpoint point without a GET. A later index records an anomaly and aborts. Replay rejects unexpected or repeated suppressions and all genuine drops. See `validation.json` for suppressions and missing, duplicate and unexpected arrival counts. Generic k6 iteration totals can include suppressed invocations. Only `vc4_data_ms` represents workload requests.

Each admissible invocation targets the UTC epoch plus its own slot. Early invocations may request at most eight sleeps totaling at most one second. A clock rollback during the wait, an exhausted budget or excessive lateness aborts execution. Replay rejects early starts and retains the one-second maximum deviation, phase checks and drain requirements.

UTC minute-aligned starts. Each of three synchronized tenants issues one GET /api/data?endpoint=/api/data per scheduled iteration. Two training cycles precede three measured cycles. Each 300-second cycle uses 120 seconds at 6/min, 120 seconds at 60/min and 60 seconds at 6/min per tenant. This yields 138 requests per tenant per cycle, 828 total training and 1,242 total measured. Each segment preallocates and caps six VUs per tenant. The 45 scenarios can allocate substantially more VUs than the active segment. Confirm generator headroom. The timeout is five seconds, the drain allowance ten seconds and maximum start deviation one second. No request retries or redirects. The limiter remains 100 requests per 60 seconds. The 40/min nominal margin must be checked against actual starts.

All scenarios use signed JWTs. Only disabled requests carry the protected bypass. Only predictive mode enables scheduled warming. All use live forecasting. Validate HTTP 200 and the exact expected tenant body. A wrong 200 body aborts k6. Every failed attempt remains local, even if no complete stream could be sealed.

The collector uses the protected dashboard metrics endpoint on the isolated network. It compares two complete drained reads near second 597, after the final training arrival at 590, and again after second 1500. Four bounded attempts with 0.6-second HTTP timeouts are allowed. Independent Micrometer and scheduler reads require stable counters. Reject boundary overlap, restart, counter regression, incomplete identities, incorrect schema, bad counters, drops, timing violations, service failures, response errors and corrupt artifacts. The end check is conservative when an operation cannot be assigned to a single window.

Replay accepts both serial batches in [597, 600) and [1500, 1510) seconds from the UTC epoch. These intervals allow collection and retries up to the collector deadlines. Each pair must follow the preceding requests' completion and the baseline must precede measured arrivals. The 150 ms inter-batch pause allows 1 ms of timestamp precision loss. A stable pair requires zero in-flight work. Intermediate diagnostics can observe work in progress.

Reconcile each tenant from fresh counters to the baseline, then from baseline to finish. Each request contributes one hit or miss. Bypass produces one miss and one bypass fetch. Ordinary misses can share a leader or find a value on the second read. In an isolated healthy cache, positive misses require a request fetch or a predictive write during the drained interval. Acknowledged predictive writes must reconcile with predictive fetches. Reject failures and outage traffic.

The cache, scheduler and origin counters are sampled separately. Two matching reads cannot prove atomicity or exclude a write in the gap between the baseline and the first measured request. Counter deltas cover the actual snapshots. During rehearsal and pilot, compare UTC capture times with request starts and ends, forecast history, scheduler logs and write events near both boundaries. Check for clock jumps, retries, in-flight work and misattributed writes. Retain and investigate ambiguous evidence before accepting a run.

Five-second file observations preserve forecast changes. Per-cycle diagnostic snapshots at +57, +118 and +131 seconds surround warming and burst entry. Compare cache-aside activity with the first ten seconds of burst latency. Quiet traffic can already repopulate the cache. Do not force cache misses to favor prediction. Events are second-resolution timing evidence, with a bounded app event log. A high-confidence rhythm forecast and a predictive write before a corresponding predicted spike are required per tenant. Timing matches are approximate. Report all missed activations and failed attempts to avoid selection bias. They are excluded from valid paired summaries and remain visible. A neutral or unfavorable activated outcome is valid.

Replay requires every observation in order. For a diagnostic at second S, tenant position i (1 through 3) must be captured in [S, S + 2 + 0.6i) seconds in serial order. This budgets the collector's two-second wake allowance and one HTTP timeout per tenant through i. It is an evidence acceptance limit, even if individual socket operations take longer. The +118 read must also precede the scheduled +120 burst. Timestamps use the shared UTC clock. File-only rows carry scheduled slots without app capture times.

## Evidence and analysis

Raw artifacts live under D:\VeloCache-Benchmarks\Phase-4\<id>\<slot>\<attempt>. The experiment root stores experiment.json, identity.json and execution.lock. Attempts include manifest.json, session.json, states, ownership.json, runtime.json, redacted service logs, samples/k6-raw.ndjson, counters/{start,end,events}.json, counters/history.ndjson, data-samples.ndjson, validation.json and receipt.json. A crash can leave only a subset. SHA-256 detects accidental corruption and does not authenticate the writer. Local durability depends on NTFS, Docker file sharing and storage write caches.

```powershell
# Offline after evidence review. Creates a new directory each time. No staging.
python $Harness status $Full
python $Harness export $Full
```

Export creates benchmarks/results/phase-4/<id>/<unique-export>/ with manifest, comparison, normalized request samples for accepted attempts and checksums. Scenario names contain tenant indices, cycle numbers and segment names. Only approved fields are exported. Review the output for sensitive information before manually tracking it. Never move private raw files to this tree. Incomplete exports have complete=false.

Offered, initiated and successful throughput are scheduled, attempted and correct responses divided by scheduled seconds. The measured denominator is 900 s. Fixed-rate delivery does not establish maximum capacity. HTTP errors exclude transport failures and include 429s. HTTP, transport and body error percentages use initiated requests. Drop percentage uses scheduled iterations. Only exact successful bodies enter nearest-rank latency percentiles in ms. Sort the raw k6 durations and take the ceiling of n times the percentile fraction, indexed from one.

Cache hit percentage uses hits divided by hits plus misses, unavailable for bypass. Origin attempts and completions sum the four source deltas separately. Request origins exclude predictive calls. Per-success origin load divides attempts by correct responses. Warming success divides acknowledged writes by attempts. Relative change is 100 times candidate minus baseline, divided by baseline. Zero denominators yield null. Report per-round paired changes and median and range of run-level statistics. No pooling or averaging of percentiles is implied.

Pilot workload time is 75 minutes and official time 225 minutes. Budget 5.5–7 hours combined before retries and debugging, with roughly 1 GiB reserved for local evidence. Keep individual attempts away from UTC midnight. Do not rely on the estimates until the pilot confirms resource use.

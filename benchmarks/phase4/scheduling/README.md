# Protocol 2 scheduling verification

These isolated tests exercise traffic generation without the application, official benchmark runner, database or forecast services. **Obtain separate mentor approval before a live run.** The commands below are proposed procedures.

## Offline review

From D:\VeloCache with Python 3.11+ and Node with VM modules, run

```powershell
python -B -m unittest discover -s benchmarks/phase4/scheduling -p "test*.py" -v
node --check benchmarks/phase4/scheduling/setup.mjs
```

The Python suite feeds the receiver's in-memory token responses to the production setup function in Node with mock HTTP and time. It also checks failed status, malformed response, retry and exhaustion. The receiver returns HTTP 200 and three nonempty dot-separated parts as plain text, with no newline or JSON wrapper. The workload only checks status and part count. These process-local opaque tokens have no application privileges. No socket, live workload or Docker daemon is used in these tests.

## Before approval for execution

Review the source, project isolation and image IDs. The pins come from the original experiment contract. Verify that D:\VeloCache-Scheduling is a dedicated local directory or absent, is not redirected and is shared with Docker Desktop. Use a local Linux engine and Compose v2 with Windows bind mounts. Do not display resolved Compose configuration, full inspect output or environment variables. The runner passes an ephemeral synthetic setup secret between the two isolated services.

| Service | Local reference | Required image ID | CPU | MiB |
|---|---|---|---:|---:|
| k6 | grafana/k6:1.2.3 | sha256:4f82892217f3110cb233e2b2622bcc97fabc70f14bd241fbfbfe7305105c68aa | 1 | 768 |
| app (receiver only) | python:3.11-slim | sha256:460ebf263e489b10d56154d7e3f4380623a3dbbb28c1c71d49a0a9766864801d | 0.5 | 256 |

Each run creates a UUID project, three synthetic tenants and a new evidence folder under D:\VeloCache-Scheduling. It copies the generator byte-for-byte, mounts the selected profile read-only as workload.json, and records SHA-256 for all runtime inputs. The receiver and k6 have separate writable output directories. Inputs and container roots are read-only. Only the project-internal network is used. There are no published ports, named volumes, builds, pulls or automatic removals.

The runner checks the resolved configuration, local image IDs and created container IDs, ownership, limits and network before starting the receiver. Readiness requires a successful in-container TCP probe on port 8080, a running healthy receiver without restarts and a visible ledger. The probe opens and closes a connection without sending an HTTP request. k6 starts with 20–130 seconds left before a minute-aligned UTC epoch. A missed window fails the repetition. Short runs allow 20 seconds for readiness and 220 seconds for k6 including setup and drain.

## Short profile

Run the following block **once per approved repetition**, three times in total. Use a fresh invocation each time. Stop on any failure, retain that directory and seek review before proceeding. Never overwrite or silently substitute a failed repetition.

```powershell
Set-Location D:\VeloCache
$tool = 'benchmarks/phase4/scheduling'
$log = @(python -B "$tool/run.py" --approved-short)
$exitCode = $LASTEXITCODE
$log
if ($exitCode -ne 0) { throw 'Preserve failed repetition for review' }
$folder = $log[0]
python -B "$tool/check.py" "$folder"
if ($LASTEXITCODE -ne 0) { throw 'Replay failed' }
```

The runner stops only its verified containers, records final state and leaves resources in place. No cleanup runs automatically. An interrupted or incomplete run, or any run missing a successful checked receipt, is ineligible. If Docker becomes unavailable, inspect ownership and running state separately before recovery.

## Evidence and independent acceptance

Keep inputs, hashes, plan, manifest, readiness, runtime, receiver/ledger.ndjson, samples/raw.ndjson, result or failure, and receipt together. A preflight failure may have only partial artifacts. Treat the directory as private. SHA-256 detects changes to sealed files but does not authenticate the writer. Recheck with the matching checker revision.

Every repetition must pass independently.

- Three successful sequential token POSTs before the epoch, one per tenant. This readiness-controlled test rejects setup retries. Exclude setup from workload counts.
- Three tenants, two 30-second cycles, 18 scenarios, six VUs per scenario. Per tenant and cycle, quietA at second 0, burst at 10 through 19, quietB at 20. Repeat with offset 30. Each tenant has 24 GETs. There must be 36 training and 36 measurement GETs, 72 in total.
- Derive the expected identities independently. Every identity must appear exactly once with the correct scenario, tenant, iteration and slot. Require HTTP 200, the correct response body, finite duration and observed client start and end. Signed skew is start minus epoch minus 1000 times slot. Require 0 through 1000 ms inclusive. Enforce phase windows [0,30) and [30,60), the 5-second timeout plus the existing 100 ms elapsed-time allowance and the 10-second drain boundary.
- Match each sample to exactly one same-tenant receiver arrival and one same-scenario k6 GET completion inside the observed client interval at millisecond precision. Require receiver time no later than completion. Reject reuse, omissions, extras or ambiguous matches. The unmodified generator sends no unique request ID. Overlapping intervals may therefore conservatively invalidate a run.
- Allow at most one endpoint suppression per scenario with the correct index, slot and reason, within one second of the endpoint. Suppressions are never GETs. Check per-scenario completed iterations against planned requests plus suppressions. Reject all dropped iterations, invalid suppressions or other unexpected traffic.
- Require clean exits, pinned image identity, no restarts or OOM kills, unchanged inputs and a matching receipt and replay. Review each signed skew and suppression in result.json. Do not pool runs or use this as a performance benchmark.

## Full profile

The full path uses a fresh vc4f- project and the official 1,500-second workload.json. It checks the exact reviewed generator, workload and original checker bytes before provisioning. Line-ending changes affect these hashes. The original check.py remains the replay entry point for short runs. Use full_check.py only for full runs.

After separate approval, run once from D:\VeloCache in PowerShell.

```powershell
$tool = 'benchmarks/phase4/scheduling'
$log = @(python -B "$tool/run.py" --approved-full)
$exitCode = $LASTEXITCODE
$log
if ($exitCode -ne 0) { throw 'Preserve failed repetition for review' }
$folder = $log[0]
python -B "$tool/full_check.py" "$folder"
if ($LASTEXITCODE -ne 0) { throw 'Full replay failed' }
```

Full runs allow 30 seconds for receiver readiness and 1,680 seconds for k6. This covers up to 130 seconds before the epoch, 1,500 seconds of traffic, 10 seconds of drain and 40 seconds of process overhead. An exit over one second before the end fails. For a smaller early exit the runner waits to the wall-clock end before recording receiver health. Each run records ready.json before k6, pre-stop.json after successful k6 completion and runtime.json after shutdown. Both running snapshots must be healthy. Post-stop health is diagnostic. Require both processes to exit with code zero without restarts or OOM kills.

Full acceptance requires all of the following.

- Three sequential successful token POSTs, reconciled in setup order. No setup failures or retries. No workload traffic in setup.
- Five cycles, 45 scenarios and 2,070 matched GETs. Each tenant starts 12 quietA requests at seconds 0 through 110 in steps of ten, 120 burst requests at 120 through 239, and six quietB requests at 240 through 290 in steps of ten. Repeat every 300 seconds.
- Training [0,600) has 828 GETs, 276 per tenant. Measurement [600,1500) has 1,242 GETs, 414 per tenant. The first ten seconds of each measured burst total 90 GETs. Final slots are 1490 for all three tenants. No GET at 1500.
- Every request has a unique planned identity, a correct body, HTTP 200 and a unique match in both the receiver ledger and HTTP metrics. Apply the short profile's chronology, latency, suppression and drop checks. Enforce signed skew of 0 through 1,000 ms inclusive without phase crossings. Reject duplicate, missing, unexpected or ambiguous arrivals. Permit zero or one valid endpoint suppression per scenario. All point times must be within the workload and drain window, except setup.
- Require a valid receipt and independent replay. Review result.json for signed skew in ms by phase and cycle, the first and last arrivals of every segment, the three final requests, all matches and each suppression. A rehearsal is not an application performance measurement.

After a create attempt, provision.json records resource discovery separately for the network and each service. Candidates alone do not establish ownership. Cleanup rechecks identity before stopping each owned container independently. Inspect runtime.json for stop errors even when failure.json reports an earlier failure. A timed-out provisioning command can leave resources outside the discovery snapshot. Reinspect before any manual action. Never reuse a failed directory.

## Proposed cleanup after separate authorization

Keep evidence and the stopped resources until review. For a complete repetition set $folder to that exact printed directory. Run the checks below for each repetition. Never use project-wide prune, force removal or volume deletion. For a partial manifest, running container or mismatch, stop and request manual ownership review.

```powershell
$m = Get-Content -LiteralPath (Join-Path $folder 'manifest.json') -Raw | ConvertFrom-Json
$p = $m.project
if ($p -cnotmatch '^vc4[sf]-[a-f0-9]{32}$' -or $folder -ne "D:\VeloCache-Scheduling\$p") { throw 'Wrong folder' }
$ids = @()
foreach ($service in 'k6','app') {
    $id = $m.containers.$service
    if ($id -cnotmatch '^[a-f0-9]{64}$') { throw 'Invalid container ID' }
    $info = docker inspect --type container --format '{{.Id}} {{.State.Status}}' $id
    if ($LASTEXITCODE -ne 0 -or $info -cne "$id exited") { throw 'Container identity or state' }
    $labels = docker inspect --type container --format '{{json .Config.Labels}}' $id | ConvertFrom-Json
    if ($LASTEXITCODE -ne 0 -or $labels.'vc4.schedule' -cne $p -or $labels.'com.docker.compose.project' -cne $p -or $labels.'com.docker.compose.service' -cne $service) { throw 'Container ownership' }
    $ids += $id
}
$network = $m.network
if ($network -cnotmatch '^[a-f0-9]{64}$') { throw 'Invalid network ID' }
$info = docker network inspect --format '{{.Id}} {{.Name}} {{.Internal}} {{len .Containers}}' $network
if ($LASTEXITCODE -ne 0 -or $info -cne "$network ${p}_isolated true 0") { throw 'Network identity or endpoints' }
$labels = docker network inspect --format '{{json .Labels}}' $network | ConvertFrom-Json
if ($LASTEXITCODE -ne 0 -or $labels.'vc4.schedule' -cne $p -or $labels.'com.docker.compose.project' -cne $p) { throw 'Network ownership' }
# Only after the separate cleanup authorization and successful checks above
docker container rm $ids
if ($LASTEXITCODE -ne 0) { throw 'Stop cleanup' }
docker network rm $network
if ($LASTEXITCODE -ne 0) { throw 'Review network manually' }
```

Keep all host evidence directories intact after any authorized container cleanup.

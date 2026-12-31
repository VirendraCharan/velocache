"""Offline verifier and one-time publication checks for the audited Phase 4 run.

Default mode reads only the public package. Private modes require the original
receipts and read the four generated credentials per project in memory.
"""
import argparse
from collections import Counter
from datetime import datetime, timezone
import hashlib
import json
import math
from pathlib import Path
import re
import stat
from statistics import median

EXPERIMENT = "p4-20261230T182408Z-6a1e5a3c-96852ca66186"
COMMIT = "6a1e5a3c56628d5001bb90fec51f55d5d7862914"
IDENTITY = "aed0fac0247e9a5535fc88369110e6960fbc7fe610d9ad3a66cc20f9711df6eb"
CONTRACT = "85c5672259eaebe0072c526b0d8cdb9eb458581a1acb59439366f793c88dc6f6"
ENVIRONMENT = "6ad8132f2a899df12686829db36bf0621672b20cd91a9c68a4b94ad1539a51f5"
RECEIPTS = "9224f4d081331dabda6746db54439e1a9174f91c3d9d25b63406dc0562f70c6c"
MODES = ("cache-disabled", "cache-aside", "predictive-warming")
IDS = """ce8e7ccca9e74fc793f0b17e1464f0fe 48a50fbfc5e04765b79432b46d1993f5
231c13bb12ec4344b2f3b79cf654b278 a8a28750d8314ce8b48449260fcf1f57
e02de783c1e14cecabe2828401e5d7ca 55f9f5acf2cf49248b10fe58a06cab71
12231b2628534773b34047ee474758f0 97a7d811bbdf4079931d16c515f7c4c4
baadb38d9a28422bb6b28c79255e3118""".split()
PLAN = [dict(round=i//3 + 1, mode=MODES[(i//3 + i) % 3], attempt="attempt-0001-" + uid)
        for i, uid in enumerate(IDS)]
FILES = {s["attempt"] + ".json" for s in PLAN} | {"manifest.json", "comparison.json"}
PRIVATE_FILES = set("""manifest.json ownership.json runtime.json samples/k6-raw.ndjson
counters/start.json counters/end.json counters/events.json counters/history.ndjson
validation.json data-samples.ndjson session.json app.log forecaster.log collector.log
k6.log postgres.log redis.log""".split())
SOURCES = ("REQUEST_BYPASS", "REQUEST_CACHE_ASIDE", "REQUEST_OUTAGE", "PREDICTIVE")
PERCENTILES = ("p50Ms", "p95Ms", "p99Ms")
PHASES = ("training", "measurement", "burstEntry")
SENSITIVE = re.compile(
    r"(?i)eyJ[\w-]+\.[\w-]+\.[\w-]+|authorization\b|bearer\s|password|"
    r"(?:ops|api|dev)[_-]?key|secret|(?:https?|jdbc):|[a-z]:[\\/]|\\\\|"
    r"/(?:users|home|tmp|mnt|etc|var)/|[\w.-]+@[\w.-]+|[\x00-\x08\x0b\x0c\x0e-\x1f]")


def require(condition, message="schema or value mismatch"):
    if not condition:
        raise ValueError(message)


def encode(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False)


def fingerprint(value):
    return hashlib.sha256(encode(value).encode()).hexdigest()


def same(actual, expected, message="unexpected content"):
    # Canonical comparison also distinguishes booleans from integers.
    require(encode(actual) == encode(expected), message)


def fields(value, names):
    require(type(value) is dict and set(value) == set(names))


def unique(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, "duplicate key")
        result[key] = value
    return result


def finite(token):
    value = float(token)
    require(math.isfinite(value), "non-finite number")
    return value


def decode(text):
    return json.loads(text, object_pairs_hook=unique, parse_float=finite, parse_constant=finite)


def scan(value, secrets=()):
    if isinstance(value, dict):
        for key, item in value.items():
            scan(key, secrets)
            scan(item, secrets)
    elif isinstance(value, list):
        for item in value:
            scan(item, secrets)
    elif isinstance(value, str):
        require(not SENSITIVE.search(value) and not any(s in value for s in secrets),
                "sensitive content")


def safe(path):
    require(".." not in path.parts, "unsafe path")
    absolute = path.absolute()
    for p in (*reversed(absolute.parents), absolute):
        info = p.lstat()
        require(not stat.S_ISLNK(info.st_mode) and
                not getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT,
                "redirected path")
    require(absolute.resolve(strict=True) == absolute, "redirected path")
    if stat.S_ISREG(info.st_mode):
        require(info.st_nlink == 1, "linked file")
    else:
        require(stat.S_ISDIR(info.st_mode), "unexpected file type")
    return path


def directory(path, names):
    fields({safe(p).name: None for p in safe(path).iterdir()}, names)


def load(path):
    return decode(safe(path).read_text(encoding="utf8"))


def lines(path):
    with safe(path).open(encoding="utf8") as stream:
        for line in stream:
            yield decode(line)


def inventory(root, names):
    # Only names constructed locally, never keys supplied by a checksum file.
    result = {}
    for name in sorted(names):
        require(re.fullmatch(r"[\w.-]+(?:/[\w.-]+)*", name) and
                all(part not in (".", "..") for part in name.split("/")), "unsafe inventory")
        with safe(root / name).open("rb") as stream:
            result[name] = hashlib.file_digest(stream, "sha256").hexdigest()
    return result


def verify_inventory(root, names, supplied):
    fields(supplied, names)
    same(supplied, inventory(root, names), "checksum mismatch")


def schedule(cfg):
    requests, endpoints, bursts = {}, {}, []
    offset = 0
    for cycle in range(cfg["trainingCycles"] + cfg["measuredCycles"]):
        if cycle == cfg["trainingCycles"]:
            training = offset
        for segment in cfg["segments"]:
            if segment["name"] == "burst" and cycle >= cfg["trainingCycles"]:
                bursts.append(offset)
            stop = offset + segment["seconds"]
            slots = range(offset, stop, 60 // segment["perMinute"])
            for tenant in range(cfg["tenants"]):
                scenario = f"t{tenant}_c{cycle}_{segment['name']}"
                for i, slot in enumerate(slots):
                    requests[tenant, slot] = (scenario, i)
                endpoints[scenario] = dict(scenario=scenario, tenant=tenant, iteration=len(slots),
                                           slot=stop, reason="endpoint")
            offset = stop
    return requests, endpoints, training, offset, bursts


def percentile(ordered, p):
    return ordered[(len(ordered) * p + 99) // 100 - 1]


def traffic(values, seconds, burst=False):
    ordered = sorted(values)
    n = len(ordered)
    result = dict(scheduled=n, attempted=n, successful=n, failed=0, httpErrors=0, http429=0,
                  transport=0, incorrect=0, offeredRps=n/seconds, successfulRps=n/seconds,
                  httpErrorPct=0.0, http429Pct=0.0)
    if not burst:
        result.update(dropped=0, dropPct=0.0, transportPct=0.0, incorrectPct=0.0,
                      failedPct=0.0, initiatedRps=n/seconds)
    result.update({f"p{p}Ms": percentile(ordered, p) for p in (50, 95, 99)})
    return result


def replay(rows, cfg, epoch, suppressed):
    expected, endpoints, split, end, bursts = schedule(cfg)
    require(len({s["scenario"] for s in suppressed}) == len(suppressed))
    for s in suppressed:
        same(s, endpoints[s["scenario"]], "unexpected suppression")
    training, measured, entry, skews = [], [], [], []
    times = [[] for _ in range(cfg["tenants"])]
    last = 0
    for row in rows:
        fields(row, "scenario tenant iteration slot started ended status valid ms".split())
        require(all(type(row[k]) is int for k in ("tenant", "iteration", "slot", "started",
                                                  "ended", "status")))
        t, slot, ms = row["tenant"], row["slot"], row["ms"]
        require(expected.pop((t, slot), None) == (row["scenario"], row["iteration"]),
                "unexpected or duplicate arrival")
        require(row["valid"] is True and row["status"] == 200 and type(ms) in (float, int)
                and 0 <= ms <= cfg["timeoutSeconds"] * 1000)
        start = row["started"] - epoch
        skew = start - slot * 1000
        require(0 <= skew <= cfg["maxSkewMs"] and start < end * 1000 and
                (start < split * 1000) == (slot < split) and
                0 <= row["ended"] - row["started"] <= cfg["timeoutSeconds"] * 1000)
        times[t].append(start)
        (training if slot < split else measured).append(ms)
        if any(b <= slot < b + 10 for b in bursts):
            entry.append(ms)
        if slot >= split:
            skews.append(skew)
        last = max(last, row["ended"] - epoch)
    require(not expected and (len(training), len(measured), len(entry)) == (828, 1242, 90))
    for series in times:
        series.sort()
        require(all(b-a >= 60000 for a, b in zip(series, series[100:])))
    measure = traffic(measured, end - split)
    measure.update(maxStartSkewMs=max(skews), drainMs=max(0, last - end * 1000))
    require(measure["drainMs"] <= cfg["drainSeconds"] * 1000)
    return dict(training=traffic(training, split), measurement=measure,
                burstEntry=traffic(entry, 10 * len(bursts), burst=True))


def counter_keys():
    return {"hits", "misses"} | {f"{s}.{field}" for s in (*SOURCES, "warming")
        for field in ("attempts", "writeSuccesses" if s == "warming" else "successes", "failures")}


def delta(before, after):
    fields(after, counter_keys())
    require(all(type(v) is int and v >= before[k] for k, v in after.items()))
    return {k: v - before[k] for k, v in after.items()}


def reconcile(counts, mode, n):
    hits, misses = counts["hits"], counts["misses"]
    bypass, aside, outage, predictions = [counts[s + ".attempts"] for s in SOURCES]
    for s in SOURCES:
        require(counts[s + ".successes"] == counts[s + ".attempts"] and not counts[s + ".failures"])
    require(hits + misses == n and not outage and not counts["warming.failures"])
    require(predictions == counts["warming.attempts"] == counts["warming.writeSuccesses"])
    if mode == MODES[0]:
        require(bypass == n and not hits and not aside)
    else:
        require(not bypass and aside <= misses and (not misses or aside + predictions))
    require(mode == MODES[2] or not predictions)


def origins(group, mode):
    n = sum(c["hits"] + c["misses"] for c in group)
    hits = sum(c["hits"] for c in group)
    calls = sum(c[s + ".attempts"] for c in group for s in SOURCES[:3])
    proactive = sum(c["PREDICTIVE.attempts"] for c in group)
    total = calls + proactive
    return dict(hits=hits, misses=n-hits, hitPct=None if mode == MODES[0] else 100*hits/n,
                originAttempts=total, originSuccesses=total, originFailures=0,
                requestOrigins=calls, predictiveOrigins=proactive, originsPerSuccess=total/n,
                requestOriginsPerSuccess=calls/n, predictiveOriginsPerSuccess=proactive/n,
                warmingAttempts=proactive, writes=proactive,
                warmingSuccessPct=100.0 if proactive else None)


def verify_run(plan, rows, cfg, evidence, result):
    fields(evidence, "attempt epochMs setup tenants".split())
    i = PLAN.index(plan)
    require(evidence["attempt"] == plan["attempt"])
    epoch = evidence["epochMs"]
    require(type(epoch) is int and epoch == 1798655280000 + i * 1620000)
    setup = evidence["setup"]
    fields(setup, ("200", "1100", "1212"))
    require(all(type(x) is int and x >= 0 for x in setup.values()) and setup["200"] == 3
            and sum(setup.values()) == (12 if i in (4, 7) else 13))
    suppressed = result["suppressed"]
    phases = replay(rows, cfg, epoch, suppressed)
    mode = plan["mode"]
    baselines, changes, activation, diagnostics = [], [], [], []
    require(type(evidence["tenants"]) is list and len(evidence["tenants"]) == 3)
    for t, tenant in enumerate(evidence["tenants"]):
        fields(tenant, ("baseline", "final", "opportunities", "windows"))
        base = tenant["baseline"]
        reconcile(delta(dict.fromkeys(counter_keys(), 0), base), mode, 276)
        diff = delta(base, tenant["final"])
        reconcile(diff, mode, 414)
        baselines.append(base)
        changes.append(diff)
        require(base["PREDICTIVE.attempts"] == 0)
        events = tenant["opportunities"]
        require(type(events) is list and len(events) == (3 if mode == MODES[2] else 0))
        require(len(events) == diff["warming.writeSuccesses"])
        for spike, event in zip(schedule(cfg)[-1], events):
            fields(event, ("spike", "generatedMs", "event"))
            require(all(type(x) is int for x in event.values()))
            require(event["spike"] == spike and 0 < spike - event["event"] <= 60 and
                    -1000 < event["event"] * 1000 - event["generatedMs"] <= 900000)
        if events:
            activation.append(dict(eligible=len(events), matched=len(events), writes=len(events)))
        windows = tenant["windows"]
        require(type(windows) is list and len(windows) == 3)
        for j, window in enumerate(windows):
            fields(window, ("hits", "misses", "requestOrigins", "preBurstWrites"))
            require(all(type(x) is int and 0 <= x <= 20 for x in window.values()))
            require(window["preBurstWrites"] == int(bool(events)))
            diagnostics.append(dict(tenant=t, burst=j+1, **window))
    phases["measurement"].update(origins(changes, mode))
    expected = dict(**plan, **phases, valid=True, reasons=[], droppedAllPhases=0,
                    missingArrivals=0, duplicateArrivals=0, unexpectedArrivals=0,
                    tenantDeltas=changes, activation=activation, burstDiagnostics=diagnostics,
                    suppressed=suppressed)
    same(result, expected, "individual result mismatch")
    return expected, origins(baselines, mode)

def ranges(rows):
    result = {}
    for key in rows[0]:
        values = [r[key] for r in rows if r[key] is not None]
        result[key] = (dict(minimum=min(values), maximum=max(values), median=median(values))
                       if values else None)
    return result


def change(a, b):
    return None if not a or b is None else 100 * (b-a) / a


def comparisons(runs, training):
    summaries = {}
    for mode in MODES:
        selected = [(r, c) for r, c in zip(runs, training) if r["mode"] == mode]
        summaries[mode] = {p: ranges([{**r[p], **(c if p == "training" else {})}
                                      for r, c in selected]) for p in PHASES}
    pairs, extended = [], {}
    index = {(r["round"], r["mode"]): r for r in runs}
    for rnd in (1, 2, 3):
        for left, right in ((0, 1), (1, 2), (0, 2)):
            a, b = MODES[left], MODES[right]
            x, y = index[rnd, a], index[rnd, b]
            m, n = x["measurement"], y["measurement"]
            keys = (*PERCENTILES, "requestOrigins", "originAttempts")
            if right == left + 1:
                changes = {k: dict(delta=n[k]-m[k], pct=change(m[k], n[k])) for k in keys}
                pairs.append(dict(round=rnd, baseline=a, candidate=b, changes=changes))
            row = {k: change(m[k], n[k]) for k in keys}
            row.update({"burst." + k: change(x["burstEntry"][k], y["burstEntry"][k])
                        for k in PERCENTILES})
            row["hitPoints"] = None if m["hitPct"] is None else n["hitPct"]-m["hitPct"]
            extended.setdefault(b + " vs " + a, []).append(row)
    legacy = {mode: summary["measurement"] for mode, summary in summaries.items()}
    return (dict(attempts=runs, paired=pairs, perRunMedianAndRange=legacy), summaries,
            {k: dict(rounds=v, summary=ranges(v)) for k, v in extended.items()})


# Rounded acceptance references from the independent audit. Never used as inputs.
AUDIT = (
    """-96.2973 -96.3606 -96.2584 -96.2973
-93.6889 -94.1882 -94.2453 -94.1882
-2.1521 -1.6617 -1.5608 -1.6617
-96.3529 -96.1812 -96.0047 -96.1812
-94.6396 -93.9210 -94.3189 -94.3189
-93.5017 0.6983 -0.3143 -0.3143
-98.3092 -98.2287 -98.1481 -98.2287
-98.3092 -98.2287 -98.1481 -98.2287""",
    """3.2851 2.4275 -1.0651 2.4275
-12.0396 -5.2837 3.4227 -5.2837
-0.3603 -1.1275 0.0951 -0.3603
4.5364 -5.6912 -2.5993 -2.5993
-10.1052 -20.8227 -4.7769 -10.1052
-6.8622 -92.6694 -93.3005 -92.6694
-19.0476 -22.7273 -17.3913 -19.0476
23.8095 18.1818 21.7391 21.7391
0.3221 0.4026 0.3221 0.3221""",
    """-96.1757 -96.2722 -96.2983 -96.2722
-94.4487 -94.4953 -94.0483 -94.4487
-2.5046 -2.7705 -1.4672 -2.5046
-96.1875 -96.3985 -96.1086 -96.1875
-95.1813 -95.1868 -94.5902 -95.1813
-93.9476 -92.6182 -93.3216 -93.3216
-98.6312 -98.6312 -98.4702 -98.6312
-97.9066 -97.9066 -97.7456 -97.9066"""
)


def audit_pairs(pairs):
    metrics = (*PERCENTILES, *("burst." + k for k in PERCENTILES),
               "requestOrigins", "originAttempts", "hitPoints")
    for pair, reference in zip(pairs.values(), AUDIT, strict=True):
        for key, row in zip(metrics, reference.splitlines()):
            values = [r[key] for r in pair["rounds"]] + [pair["summary"][key]["median"]]
            require(" ".join(f"{v:.4f}" for v in values) == row, "paired change mismatch")


def manifest(environment):
    # Pin the entire reviewed environment, including every nested key and string.
    require(fingerprint(environment) == ENVIRONMENT, "unapproved environment")
    return dict(experiment=EXPERIMENT, kind="full", environment=environment,
                complete=True, protocolHash=CONTRACT)


def calculate(meta, comparison, observations, evidence):
    same(meta, manifest(meta["environment"]), "manifest mismatch")
    cfg = meta["environment"]["workload"]
    fields(observations, (p["attempt"] for p in PLAN))
    runs, training = [], []
    for p, data, result in zip(PLAN, evidence, comparison["attempts"], strict=True):
        run, counters = verify_run(p, observations[p["attempt"]], cfg, data, result)
        runs.append(run)
        training.append(counters)
    expected, summaries, pairs = comparisons(runs, training)
    same(comparison, expected, "comparison mismatch")
    audit_pairs(pairs)
    measured = [r["measurement"] for r in runs]
    totals = dict(training=sum(r["training"]["successful"] for r in runs),
                  measured=sum(m["successful"] for m in measured),
                  burstEntry=sum(r["burstEntry"]["successful"] for r in runs),
                  suppressed=sum(len(r["suppressed"]) for r in runs),
                  maxSkewMs=max(m["maxStartSkewMs"] for m in measured),
                  drainMs=max(m["drainMs"] for m in measured),
                  setupFailures=sum(d["setup"]["1100"] + d["setup"]["1212"] for d in evidence),
                  matched=sum(a["matched"] for r in runs for a in r["activation"]),
                  writes=sum(m["writes"] for m in measured),
                  origins=[sum(r["measurement"]["originAttempts"] for r in runs if r["mode"] == mode)
                           for mode in MODES])
    same(totals, dict(training=7452, measured=11178, burstEntry=810, suppressed=275,
                      maxSkewMs=23, drainMs=0, setupFailures=88, matched=27, writes=27,
                      origins=[3726, 66, 80]), "audit totals mismatch")
    return dict(experiment=EXPERIMENT, fingerprint=IDENTITY, evidence=evidence, totals=totals,
                privateAudit=dict(receiptEntries=153, receiptsHash=RECEIPTS,
                                  preparationMemoryBytes=7083814912, pilotMemoryBytes=7083814912,
                                  containers=54, restarts=0, oom=0),
                summaries=summaries, paired=pairs)


def snapshot(row, tenant, process, warm):
    require(row["tenantId"] == tenant and row["processId"] == process and
            row["warmingEnabled"] is warm and row["schemaVersion"] == 1)
    fields(row["origin"], SOURCES)
    result = {k: row["cache"][k] for k in ("hits", "misses")}
    for name, group in {**row["origin"], "warming": row["warming"]}.items():
        require(group["inFlight"] == 0)
        good = "writeSuccesses" if name == "warming" else "successes"
        for k in ("attempts", good, "failures"):
            result[name + "." + k] = group[k]
    return result


def private_counters(path, meta, cfg):
    tenants = meta["tenants"]
    start, end = (load(path / (k + ".json")) for k in ("start", "end"))
    process = start[0][tenants[0]]["processId"]
    warm = meta["mode"] == MODES[2]
    history = list(lines(path / "history.ndjson"))
    events = load(path / "events.json")
    diagnostics = {r["second"]: r["snapshots"] for r in history if "snapshots" in r}
    spikes = schedule(cfg)[-1]
    epoch = meta["epochMs"]
    date = datetime.fromtimestamp(epoch/1000, timezone.utc).date().isoformat()

    def offset(utc):
        return int(datetime.fromisoformat(utc + "Z").timestamp() * 1000) - epoch

    output = []
    for t in tenants:
        bounds = []
        for pair in (start, end):
            a, b = [snapshot(batch[t], t, process, warm) for batch in pair]
            same(a, b, "unstable counters")
            bounds.append(a)
        opportunities, windows = [], []
        for spike in spikes:
            early, before, after = [diagnostics[spike + s][t] for s in (-63, -2, 11)]
            windows.append(dict(
                hits=after["cache"]["hits"] - before["cache"]["hits"],
                misses=after["cache"]["misses"] - before["cache"]["misses"],
                requestOrigins=after["origin"]["REQUEST_CACHE_ASIDE"]["attempts"]
                - before["origin"]["REQUEST_CACHE_ASIDE"]["attempts"],
                preBurstWrites=before["warming"]["writeSuccesses"]-early["warming"]["writeSuccesses"]))
            if warm:
                when, = [offset(date + "T" + e["time"]) // 1000 for e in events[t]
                         if e["tenantId"] == t and e["endpoint"] == "/api/data"
                         and e["type"] == "predicted"
                         and 0 < spike - offset(date + "T" + e["time"]) // 1000 <= 60]
                generated = max(offset(f["generated_at"]) for r in history for f in r["forecasts"]
                                if f["tenant_id"] == t and f["endpoint"] == "/api/data"
                                and f.get("method") == "rhythm" and f["confidence"] == "high"
                                and offset(f["predicted_spike_at"]) == spike * 1000
                                and offset(f["generated_at"]) < (when + 1) * 1000)
                opportunities.append(dict(spike=spike, event=when, generatedMs=generated))
        output.append(dict(baseline=bounds[0], final=bounds[1], windows=windows,
                           opportunities=opportunities))
    return output


def raw(path, epoch):
    setup, data, suppressed = Counter(), [], []
    http = Counter()
    for point in lines(path):
        if point["type"] != "Point":
            continue
        metric, d = point["metric"], point["data"]
        t, value = d["tags"], d["value"]
        if metric == "http_reqs":
            require(value == 1)
            if t["name"] == "token":
                require(t["method"] == "POST" and t["status"] in ("0", "200")
                        and datetime.fromisoformat(d["time"]).timestamp()*1000 < epoch)
                setup["200" if t["status"] == "200" else t["error_code"]] += 1
            else:
                require(t["name"] == "data" and t["method"] == "GET" and t["status"] == "200")
                http[t["scenario"]] += 1
        elif metric == "dropped_iterations":
            require(value == 0)
        elif metric in ("vc4_data_ms", "vc4_suppressed"):
            row = dict(tenant=int(t["tenantIndex"]), iteration=int(t["iteration"]),
                       slot=int(t["slot"]), scenario=t["scenario"])
            if metric == "vc4_data_ms":
                require(t["valid"] == "true")
                data.append(dict(**row, started=int(t["started"]), ended=int(t["ended"]),
                                 valid=True, status=int(t["code"]), ms=float(value)))
            else:
                require(value == 1)
                suppressed.append(dict(**row, reason=t["reason"]))
    require(http == Counter(r["scenario"] for r in data))
    return dict(setup), data, suppressed


def credentials(containers):
    # Read only the retained app environments into memory. Never log Docker output.
    import subprocess
    keys = {"SPRING_DATASOURCE_PASSWORD", "VELOCACHE_OPS_KEY", "VELOCACHE_JWT_SECRET",
            "VELOCACHE_DEV_TOKEN_SECRET"}
    require(len(set(containers)) == 9 and all(re.fullmatch("[a-f0-9]{64}", c) for c in containers))
    proc = subprocess.run(["docker", "container", "inspect", "--format", "{{json .Config.Env}}",
                           *containers], capture_output=True, check=True, timeout=60)
    secrets = set()
    for line in proc.stdout.splitlines():
        for item in decode(line):
            key, _, value = item.partition("=")
            if key in keys:
                require(re.fullmatch("[0-9a-f]{64}", value))
                secrets.add(value)
    require(len(secrets) == 36, "credential check unavailable")
    return secrets

def private(root):
    doc = load(root / "experiment.json")
    require(root.name == EXPERIMENT == doc["id"] and doc["kind"] == "full")
    require(fingerprint(doc) == IDENTITY == load(root / "identity.json"))
    require(safe(root / "execution.lock").stat().st_size > 0)
    directory(root, {"experiment.json", "identity.json", "execution.lock"} |
              {slot["slot"] for slot in doc["plan"]})
    contract = doc["contract"]
    require(contract["commit"] == COMMIT and contract["protocol"] == 2 and
            fingerprint(contract) == CONTRACT)
    env = {k: v for k, v in contract.items() if k not in ("images", "workerRequirements", "sourceHashes")}
    env["imageIds"] = {k: v["id"] for k, v in contract["images"].items()}
    meta = manifest(env)
    evidence, results, receipts, apps = [], [], [], []
    observations = {}
    for slot, plan in zip(doc["plan"], PLAN, strict=True):
        folder = root / slot["slot"]
        attempt = plan["attempt"]
        directory(folder, {attempt})
        path = folder / attempt
        directory(path, {k.split("/")[0] for k in PRIVATE_FILES} | {"receipt.json", "states"})
        for sub in ("samples", "counters"):
            directory(path / sub, {k.split("/")[1] for k in PRIVATE_FILES if k.startswith(sub + "/")})
        directory(path / "states", {s + ".json" for s in
                  "allocated provisioning started training measurement validating valid".split()})
        receipt = load(path / "receipt.json")
        require(receipt["valid"] is True)
        verify_inventory(path, PRIVATE_FILES, receipt["sha256"])
        receipts.append(receipt)
        local = load(path / "manifest.json")
        same({k: local[k] for k in plan}, plan)
        require(local["identity"] == IDENTITY and local["slot"] == slot["slot"])
        apps.append(load(path / "ownership.json")["containers"]["app"])
        epoch = local["epochMs"]
        setup, rows, suppressed = raw(path / "samples/k6-raw.ndjson", epoch)
        same(rows, list(lines(path / "data-samples.ndjson")), "sample mismatch")
        observations[attempt] = rows
        result = load(path / "validation.json")
        same(suppressed, result["suppressed"])
        results.append(dict(**plan, **result))
        evidence.append(dict(attempt=attempt, epochMs=epoch, setup=setup,
                             tenants=private_counters(path / "counters", local, env["workload"])))
    require(fingerprint(receipts) == RECEIPTS, "receipts changed")
    secrets = credentials(apps)
    # Build a candidate in memory only. Check each result before using its fields in summaries.
    checked = [verify_run(p, observations[p["attempt"]], env["workload"], d, r)
               for p, d, r in zip(PLAN, evidence, results, strict=True)]
    comparison, _, _ = comparisons(*zip(*checked))
    supplement = calculate(meta, comparison, observations, evidence)
    for obj in (meta, comparison, observations, supplement):
        scan(obj, secrets)
    return meta, comparison, observations, supplement, secrets


def package(root, preparing=False, secrets=()):
    require(root.name == EXPERIMENT)
    exports = [p for p in safe(root).iterdir() if re.fullmatch("[0-9a-f]{32}", p.name)]
    require(len(exports) == 1, "expected one export")
    folder = exports[0]
    directory(root, {folder.name} if preparing else
              {folder.name, "README.md", "audit-summary.json", "publication-checksums.json"})
    directory(folder, FILES | {"checksums.json"})
    checks = load(folder / "checksums.json")
    verify_inventory(folder, FILES, checks)
    names = {folder.name + "/" + name for name in FILES | {"checksums.json"}} | {"audit-summary.json"}
    if not preparing:
        publication = load(root / "publication-checksums.json")
        verify_inventory(root, names, publication)
        scan(publication, secrets)
        scan(safe(root / "README.md").read_text(encoding="utf8"), secrets)
    meta = load(folder / "manifest.json")
    comparison = load(folder / "comparison.json")
    rows = {p["attempt"]: load(folder / (p["attempt"] + ".json")) for p in PLAN}
    for obj in (checks, meta, comparison, rows):
        scan(obj, secrets)
    return meta, comparison, rows, names


def create(path, data):
    with path.open("xb") as stream:
        stream.write((encode(data) + "\n").encode())


def verify(root, original=None, prepare=False):
    require(not prepare or original is not None)
    secrets = original[-1] if original else ()
    meta, comparison, rows, names = package(root, prepare, secrets)
    if original:
        for value, expected in zip((meta, comparison, rows), original[:3]):
            same(value, expected, "export differs from reviewed evidence")
    summary = original[3] if prepare else load(root / "audit-summary.json")
    scan(summary, secrets)
    same(summary, calculate(meta, comparison, rows, summary["evidence"]), "summary mismatch")
    if original:
        same(summary, original[3], "private evidence mismatch")
    if prepare:
        create(root / "audit-summary.json", summary)
        same(load(root / "audit-summary.json"), summary)
        checks = inventory(root, names)
        scan(checks, secrets)
        create(root / "publication-checksums.json", checks)
        verify_inventory(root, names, load(root / "publication-checksums.json"))
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("package", type=Path)
    parser.add_argument("--private", type=Path, help="original experiment for private checks only")
    actions = parser.add_mutually_exclusive_group()
    actions.add_argument("--preflight", action="store_true")
    actions.add_argument("--supplement", action="store_true")
    args = parser.parse_args()
    if args.preflight:
        require(args.private and args.package.name == EXPERIMENT and not args.package.exists())
        private(args.private)
        print("Preflight passed: 153 original checksums, 9 attempts, proposed content reviewed.")
        return
    original = private(args.private) if args.private else None
    summary = verify(args.package, original, args.supplement)
    if original:
        print("Private match: 153 original checksums and 36 credential exclusions.")
    print("Verified 11 export and 13 publication checksums, 9 runs, 81 percentiles and paired changes.")
    print(encode(summary["totals"]))


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        # Never echo untrusted JSON, paths, keys, Docker output or exception messages.
        raise SystemExit("Verification stopped: " + type(error).__name__) from None

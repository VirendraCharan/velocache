"""Append-only artifacts. The final receipt commits a checked attempt."""
import hashlib
import json
import os
import re
import uuid
from datetime import datetime, timezone

from analysis import (CFG, CYCLE, TRAIN, END, MODES, DIAGNOSTICS, HISTORY, HTTP_TIMEOUT,
                      WAKE_LIMIT, counters, evaluate, read_raw, require, stamp)

SERVICES = ("app", "forecaster", "collector", "k6", "postgres", "redis")
FORECAST_TIMESTAMP = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{3}Z")
REQUIRED = {"manifest.json", "ownership.json", "runtime.json", "samples/k6-raw.ndjson", "counters/start.json",
            "counters/end.json", "counters/events.json", "counters/history.ndjson",
            "validation.json", "data-samples.ndjson", "session.json"} | {s + ".log" for s in SERVICES}


def now():
    return datetime.now(timezone.utc).isoformat()


def encode(value):
    return json.dumps(value, sort_keys=True, allow_nan=False, separators=(",", ":"))


def write(path, obj):
    # Exclusive, immutable destinations. A crash before rename leaves an uncommitted temp.
    require(not path.exists(), "artifact already exists")
    temp = path.with_suffix("." + uuid.uuid4().hex + ".partial")
    with temp.open("x", encoding="utf8") as f:
        f.write(encode(obj) + "\n")
        f.flush()
        os.fsync(f.fileno())
    os.replace(temp, path)


def load(path):
    return json.loads(path.read_text(encoding="utf8"))


def digest(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def fingerprint(obj):
    return hashlib.sha256(encode(obj).encode()).hexdigest()


def inventory(path):
    return {f.relative_to(path).as_posix(): digest(f) for f in sorted(path.rglob("*"))
            if f.is_file() and f.parent != path / "states" and f.name != "receipt.json"}


def safe_log(text, secrets):
    for secret in secrets:
        if secret:
            text = text.replace(secret, "[redacted]")
    text = re.sub(r"[\w-]+\.[\w-]{10,}\.[\w-]{8,}", "[redacted]", text)
    return "\n".join("[redacted]" if re.search(
        r"(?i)authorization|bearer |password|secret|ops[-_]key|access.token|://[^ /]+@", line)
                     else line for line in text.splitlines())


def forecast_stamp(value):
    require(isinstance(value, str) and FORECAST_TIMESTAMP.fullmatch(value), "noncanonical forecast timestamp")
    return stamp(value)


def forecast_activity(path, meta, start, end):
    ids = meta["tenants"]
    epoch = meta["epochMs"] / 1000
    date = datetime.fromtimestamp(epoch, timezone.utc).date().isoformat()
    events = load(path / "events.json")
    require(set(events) == set(ids), "missing event group")
    opportunities = {t: {} for t in ids}
    expected = iter(HISTORY)
    seen = set()
    warm = meta["mode"] == MODES[2]
    previous = {t: counters(start[t], t, warm) for t in ids}
    final = {t: counters(end[t], t, warm) for t in ids}
    process = start[ids[0]]["processId"]
    diagnostics_by_tenant = {t: [] for t in ids}
    with (path / "history.ndjson").open(encoding="utf8") as f:
        for line in f:
            row = json.loads(line)
            second = row["second"]
            require(type(second) is int and second == next(expected, None), "unexpected collection interval")
            require(("snapshots" in row) == (second in DIAGNOSTICS), "diagnostic slot")
            if second in DIAGNOSTICS:
                require(set(row["snapshots"]) == set(ids), "diagnostic tenants")
                target = meta["epochMs"] + second * 1000
                last = target
                for position, tenant in enumerate(ids, 1):
                    s = row["snapshots"][tenant]
                    captured = stamp(s["capturedAtUtc"])
                    # One wake-up allowance and one HTTP budget per serial tenant.
                    limit = target + (WAKE_LIMIT + position * HTTP_TIMEOUT) * 1000
                    burst = CFG["segments"][0]["seconds"]
                    if second % CYCLE < burst:
                        limit = min(limit, target + (burst - second % CYCLE) * 1000)
                    require(last <= captured < limit, "diagnostic timing")
                    last = captured
                    require(s["tenantId"] == tenant and s["processId"] == process
                            and s["schemaVersion"] == 1, "diagnostic identity")
                    values = counters(s, tenant, warm, drained=False)
                    require(all(previous[tenant][k] <= v <= final[tenant][k] for k, v in values.items()),
                            "diagnostic reset")
                    previous[tenant] = values
                    diagnostics_by_tenant[tenant].append(values)
            for data in row["forecasts"]:
                t = data["tenant_id"]
                require(t in ids and data["endpoint"] == "/api/data", "forecast scope")
                require(type(data.get("schema_version")) is int and data["schema_version"] == 3,
                        "unsupported forecast schema")
                generated = forecast_stamp(data["generated_at"]) / 1000
                observed_at = data["latest_observed_at"]
                if observed_at is not None:
                    forecast_stamp(observed_at)
                predicted_at = data["predicted_spike_at"]
                spike = forecast_stamp(predicted_at) / 1000 if predicted_at is not None else None
                seen.add(t)
                if data.get("method") != "rhythm" or data["confidence"] != "high":
                    continue
                require(spike is not None, "missing rhythm spike")
                if epoch + TRAIN <= spike < epoch + END and generated < spike:
                    opportunities[t].setdefault(spike, []).append(generated)
    require(next(expected, None) is None, "missing collection intervals")
    activity = {}
    for t in ids:
        matched = set()
        for event in events[t]:
            require(event["tenantId"] == t and event["endpoint"] == "/api/data"
                    and event["type"] == "predicted", "warming event identity")
            when = stamp(date + "T" + event["time"] + "Z") / 1000
            if epoch + TRAIN <= when < epoch + END:
                for spike, generated in opportunities[t].items():
                    if 0 < spike - when <= 60 and any(-1 < when - g <= 900 for g in generated):
                        matched.add(spike)
                        break
        activity[t] = dict(eligible=len(opportunities[t]), matched=len(matched))
    entries = []
    for i, t in enumerate(ids):
        series = diagnostics_by_tenant[t]
        for j in range(0, len(series), 3):
            early, before, after = series[j:j+3]
            entries.append(dict(tenant=i, burst=j//3+1,
                preBurstWrites=before["warming.writeSuccesses"] - early["warming.writeSuccesses"],
                requestOrigins=after["REQUEST_CACHE_ASIDE.attempts"] - before["REQUEST_CACHE_ASIDE.attempts"],
                hits=after["hits"] - before["hits"], misses=after["misses"] - before["misses"]))
    return activity, entries, seen == set(ids)


def validate_ownership(path, meta, runtime):
    ownership = load(path / "ownership.json")
    project = meta["project"]
    require(re.fullmatch(r"attempt-\d{4}-[0-9a-f]{32}", path.name)
            and meta["attempt"] == ownership["attempt"] == path.name
            and project == ownership["project"] == "vc4-" + path.name.split("-")[-1],
            "ownership identity")
    ids = ownership["containers"]
    require(isinstance(ids, dict) and set(ids) == set(runtime) == set(SERVICES)
            and all(isinstance(cid, str) and re.fullmatch("[0-9a-f]{64}", cid) for cid in ids.values())
            and len(set(ids.values())) == len(SERVICES), "ownership inventory")
    for service, cid in ids.items():
        require(runtime[service]["containerId"] == cid and runtime[service]["project"] == project,
                "ownership mismatch")


def analyze(path):
    meta = load(path / "manifest.json")
    runtime = load(path / "runtime.json")
    validate_ownership(path, meta, runtime)
    counters = path / "counters"
    start, end = load(counters / "start.json"), load(counters / "end.json")
    rows, drops, suppressed = read_raw(path / "samples/k6-raw.ndjson")
    activity, entries, observed = forecast_activity(counters, meta, start[1], end[0])
    result = evaluate(meta, rows, drops, start, end, activity, suppressed)
    result["burstDiagnostics"] = entries
    if not observed:
        result["reasons"].append("missing forecast history")
    for service in SERVICES:
        state = runtime[service]
        expected = "exited" if service in ("k6", "collector") else "running"
        if state["restarts"] or state["exit"] or state["status"] != expected or state["oom"]:
            result["reasons"].append("service lifecycle")
        log = (path / (service + ".log")).read_text(encoding="utf8")
        if service == "app" and (not log or re.search(
                r"(?i)Redis .*failed|Traffic tracking failed|Skipping telemetry export|Could not read .*forecast| ERROR ", log)):
            result["reasons"].append("application diagnostics")
        if service == "forecaster" and re.search("Skipping export|forecast failed|Traceback", log):
            result["reasons"].append("worker diagnostics")
    result["valid"] = not result["reasons"]
    return result, rows


def seal(path):
    result, rows = analyze(path)
    with (path / "data-samples.ndjson").open("x", encoding="utf8") as f:
        for row in rows:
            f.write(encode(row) + "\n")
        f.flush()
        os.fsync(f.fileno())
    write(path / "validation.json", result)
    files = inventory(path)
    require(REQUIRED <= files.keys(), "missing artifacts")
    write(path / "receipt.json", dict(sha256=files, completedAt=now(), valid=result["valid"]))
    return result


def verify(path):
    receipt = load(path / "receipt.json")
    files = inventory(path)
    require(REQUIRED <= files.keys() and files == receipt["sha256"], "integrity failure")
    result, rows = analyze(path)
    require(result == load(path / "validation.json") and result["valid"] == receipt["valid"], "invalid receipt")
    with (path / "data-samples.ndjson").open(encoding="utf8") as f:
        require(rows == [json.loads(line) for line in f], "raw samples disagree")
    return result

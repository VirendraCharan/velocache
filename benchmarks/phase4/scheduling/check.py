"""Independent 60 s oracle. No imports from the benchmark or receiver."""
import hashlib
import json
import math
import sys
from collections import Counter
from datetime import datetime, timedelta, timezone
from pathlib import Path

IMAGES = {
    "app": ("python:3.11-slim", "sha256:460ebf263e489b10d56154d7e3f4380623a3dbbb28c1c71d49a0a9766864801d"),
    "k6": ("grafana/k6:1.2.3", "sha256:4f82892217f3110cb233e2b2622bcc97fabc70f14bd241fbfbfe7305105c68aa"),
}
FILES = ("workload.js", "short.json", "check.py", "receiver.py", "run.py", "compose.yml")
# Explicit offsets, independent of the producer's duration/rate/iteration calculations.
SEGMENTS = {"quietA": (0,), "burst": tuple(range(10, 20)), "quietB": (20,)}
PLAN = {f"t{t}_c{c}_{name}": (t, tuple(30*c+s for s in slots), 30*c+slots[0]+10)
        for t in range(3) for c in range(2) for name, slots in SEGMENTS.items()}


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def profile(cfg):
    expected = dict(schema=1, tenants=3, trainingCycles=1, measuredCycles=1,
                    segments=[dict(name=n, seconds=10, perMinute=r)
                              for n, r in zip(SEGMENTS, (6, 60, 6))],
                    vus=6, timeoutSeconds=5, drainSeconds=10, maxSkewMs=1000)
    require(json.dumps(cfg, sort_keys=True) == json.dumps(expected, sort_keys=True), "short profile drift")


def stamp(value):
    dt = datetime.fromisoformat(value)
    require(dt.tzinfo == timezone.utc, "non-UTC point")
    return (dt - datetime(1970, 1, 1, tzinfo=timezone.utc)) // timedelta(milliseconds=1)


def number(value):
    require(type(value) is str and value.isascii() and value.isdecimal()
            and str(int(value)) == value, "malformed index or timestamp")
    return int(value)


def unique(rows, predicate, reason):
    matches = [i for i, row in enumerate(rows) if predicate(row)]
    require(len(matches) == 1, reason)
    return matches[0]


def verify(epoch, ledger, points):
    require(type(epoch) is int and epoch > 0 and epoch % 60000 == 0, "bad epoch")
    require(len(ledger) == 75, "receiver count")
    for i, r in enumerate(ledger):
        require(all(type(r[k]) is int for k in ("seq", "received", "tenant", "status"))
                and r["seq"] == i+1 and r["tenant"] in range(3) and r["status"] == 200,
                "receiver sequence, tenant or status")
        if i < 3:
            require(r["kind"] == "token" and r["tenant"] == i and epoch-180000 <= r["received"] < epoch,
                    "receiver setup")
        else:
            require(r["kind"] == "data", "unexpected receiver traffic")

    samples, suppressed, http, tokens, iterations = {}, {}, [], [], Counter()
    for point in points:
        if point["type"] == "Metric":
            continue
        require(point["type"] == "Point", "unknown record")
        metric, data = point["metric"], point["data"]
        require(metric != "dropped_iterations", "dropped iteration")
        if metric not in ("http_reqs", "vc4_data_ms", "vc4_suppressed", "iterations"):
            require(not metric.startswith("vc4_"), "unknown custom metric")
            continue
        tags, value, when = data["tags"], data["value"], stamp(data["time"])
        if metric != "vc4_data_ms":
            require(type(value) is int and value == 1, "invalid counter point")
        if metric == "http_reqs" and tags["name"] == "token":
            require(tags["method"] == "POST" and tags["status"] == "200" and not tags.get("scenario")
                    and when < epoch, "setup HTTP")
            tokens.append(when)
            continue
        name = tags["scenario"]
        require(name in PLAN and epoch <= when < epoch+70000, "unknown or mistimed scenario")
        tenant, slots, endpoint = PLAN[name]
        if metric == "iterations":
            iterations[name] += 1
        elif metric == "http_reqs":
            require(tags["name"] == "data" and tags["method"] == "GET" and tags["status"] == "200",
                    "incorrect HTTP")
            http.append((name, when))
        else:
            index, slot = number(tags["iteration"]), number(tags["slot"])
            require(number(tags["tenantIndex"]) == tenant, "scenario tenant")
            if metric == "vc4_suppressed":
                require(tags["reason"] == "endpoint" and index == len(slots) and slot == endpoint
                        and abs(when - epoch - slot*1000) <= 1000
                        and name not in suppressed, "invalid suppression")
                suppressed[name] = dict(iteration=index, slot=slot, observedMs=when)
                continue
            key = (name, index)
            require(index < len(slots) and slots[index] == slot and key not in samples, "unexpected or duplicate GET")
            require(tags["code"] == "200" and tags["valid"] == "true" and type(value) in (int, float)
                    and math.isfinite(value) and value >= 0, "incorrect body, code or duration")
            start, end = number(tags["started"]), number(tags["ended"])
            skew = start - epoch - slot*1000
            require(0 <= skew <= 1000 and (start < epoch+30000) == (slot < 30)
                    and start < epoch+60000 and 0 <= end-start <= 5100 and end <= when, "request timing")
            samples[key] = dict(scenario=name, iteration=index, tenant=tenant, slot=slot,
                                started=start, ended=end, skewMs=skew)

    require(len(tokens) == 3 and all(ledger[i]["received"] <= t for i, t in enumerate(sorted(tokens))),
            "setup reconciliation")
    require(len(samples) == len(http) == 72, "missing samples or HTTP count mismatch")
    require(iterations == Counter({n: len(slots) + int(n in suppressed) for n, (_, slots, _) in PLAN.items()}),
            "iteration/suppression mismatch")

    # No request IDs on the wire. Reject overlap ambiguity, even if a greedy pairing could fit.
    used_receiver, used_http = set(), set()
    matched = []
    for key, row in sorted(samples.items()):
        start, end = row["started"], row["ended"]
        i = unique(ledger, lambda r: r["kind"] == "data" and r["tenant"] == row["tenant"]
                   and start <= r["received"] <= end, "missing or ambiguous receiver match")
        j = unique(http, lambda h: h[0] == key[0] and start <= h[1] <= end,
                   "missing or ambiguous HTTP match")
        require(i not in used_receiver and j not in used_http and ledger[i]["received"] <= http[j][1],
                "reused or inverted match")
        used_receiver.add(i)
        used_http.add(j)
        matched.append(dict(row, receiverSeq=i+1, received=ledger[i]["received"], httpCompleted=http[j][1]))
    counts = [sum(r["tenant"] == i for r in matched) for i in range(3)]
    training = sum(r["slot"] < 30 for r in matched)
    require(counts == [24]*3 and training == 36, "distribution")
    return dict(valid=True, training=training, measurement=len(matched)-training, total=len(matched),
                perTenant=counts, suppressed=suppressed, dropped=0, arrivals=matched)


def load(path):
    return json.loads(path.read_text(encoding="utf8"))


def records(path):
    return [json.loads(line) for line in path.read_text(encoding="utf8").splitlines()]


def check(folder):
    manifest = load(folder / "manifest.json")
    ready = load(folder / "ready.json")
    require(ready["receiver"]["health"] == "healthy" and ready["receiver"]["status"] == "running"
            and ready["receiver"]["id"] == manifest["containers"]["app"]
            and 20000 <= manifest["epochMs"] - ready["atMs"] <= 130000, "receiver readiness")
    inputs = folder / "inputs"
    require(manifest["protocol"] == 2 and manifest["hashes"] == {f: digest(inputs/f) for f in FILES}
            and digest(Path(__file__)) == manifest["hashes"]["check.py"], "input provenance")
    profile(load(inputs / "short.json"))
    runtime = load(folder / "runtime.json")
    for service, (ref, image) in IMAGES.items():
        state = runtime[service]
        require(manifest["images"][service] == dict(ref=ref, id=image) and state["image"] == image
                and state["id"] == manifest["containers"][service] and state["status"] == "exited"
                and state["exit"] == state["restarts"] == 0 and state["oom"] is False, "runtime provenance")
    return verify(manifest["epochMs"], records(folder/"receiver/ledger.ndjson"), records(folder/"samples/raw.ndjson"))


def replay(root):
    receipt = load(root / "receipt.json")
    require(receipt["valid"] is True and receipt["hashes"] == {
        p.relative_to(root).as_posix(): digest(p) for p in root.rglob("*") if p.is_file() and p != root/"receipt.json"
    }, "failed or altered repetition")
    require(check(root) == load(root/"result.json"), "replay mismatch")


if __name__ == "__main__":
    replay(Path(sys.argv[1]))
    print("PASS: 72 independently matched requests")

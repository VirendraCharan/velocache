"""Independent 1,500-second scheduling oracle and offline receipt replay."""
from collections import Counter, defaultdict
import math
from pathlib import Path
import re
import sys

import check as short
from check import IMAGES, digest, load, number, records, require, stamp, unique

FILES = ("workload.js", "workload.json", "full_check.py", "check.py", "receiver.py", "run.py", "compose.yml")
# Exact approved working-tree bytes. Do not silently switch generators or profiles.
PINNED = {
    "workload.js": "a665c88cc87aacc5f0a1447bf2d8042f28d6ac9dc23ecdbd0f0006a83839b8df",
    "workload.json": "e81a34d4ec4ccad6e03c1ff066f97de65212a3e753f74f21f1735f1a5c954693",
    "check.py": "9e8d716c5b87aa800e60564c74fd5c3c63b66e3fefe1608f11987265b5ca1d1d",
}
# Explicit half-open ranges. Neither workload.json nor production analysis defines this oracle.
SEGMENTS = {"quietA": (0, 120, 10), "burst": (120, 240, 1), "quietB": (240, 300, 10)}
PLAN = {f"t{t}_c{c}_{name}": (t, range(300*c+a, 300*c+b, step))
        for t in range(3) for c in range(5) for name, (a, b, step) in SEGMENTS.items()}
EXPECTED = {(name, i) for name, (_, slots) in PLAN.items() for i in range(len(slots))}


def inputs(folder):
    hashes = {name: digest(folder/name) for name in FILES}
    require(all(hashes[k] == v for k, v in PINNED.items())
            and hashes["full_check.py"] == digest(Path(__file__))
            and hashes["check.py"] == digest(Path(short.__file__)), "full input drift")
    return hashes


def summary(rows):
    skew = sorted(r["skewMs"] for r in rows)
    return dict(count=len(rows), perTenant=[sum(r["tenant"] == t for r in rows) for t in range(3)],
                minMs=skew[0], medianMs=(skew[(len(skew)-1)//2]+skew[len(skew)//2])/2,
                p95Ms=skew[math.ceil(len(skew)*0.95)-1], maxMs=skew[-1])


def report(rows, suppressed, setup):
    rows.sort(key=lambda r: (r["slot"], r["tenant"]))
    training = summary([r for r in rows if r["slot"] < 600])
    measurement = summary([r for r in rows if r["slot"] >= 600])
    burst = summary([r for r in rows if r["slot"] >= 600 and 120 <= r["slot"] % 300 < 130])
    cycles = [dict(summary([r for r in rows if r["slot"]//300 == c]), cycle=c,
                   phase="training" if c < 2 else "measurement") for c in range(5)]
    require(training["perTenant"] == [276]*3 and measurement["perTenant"] == [414]*3
            and burst["perTenant"] == [30]*3 and all(c["perTenant"] == [138]*3 for c in cycles),
            "phase or burst distribution")
    # Include both sides of every segment transition, the epoch and the final three GETs.
    boundaries = [r for r in rows if r["slot"] % 300 in (0, 110, 120, 239, 240, 290)]
    return dict(valid=True, scenarios=len(PLAN), total=len(rows), training=training, measurement=measurement,
                burstEntry=burst, cycles=cycles, boundaries=boundaries, final=rows[-3:], setup=setup,
                suppressed=suppressed, dropped=0, arrivals=rows)


def verify(epoch, ledger, points):
    require(type(epoch) is int and epoch > 0 and epoch % 60000 == 0, "invalid epoch")
    require(len(ledger) == 2073, "receiver count")
    received, http = defaultdict(list), defaultdict(list)
    for i, r in enumerate(ledger):
        require(all(type(r[k]) is int for k in ("seq", "received", "tenant", "status"))
                and r["seq"] == i+1 and r["tenant"] in range(3) and r["status"] == 200, "receiver record")
        if i < 3:
            require(r["kind"] == "token" and r["tenant"] == i
                    and epoch-180000 <= r["received"] < epoch, "receiver setup")
        else:
            require(r["kind"] == "data", "unexpected receiver traffic")
            received[r["tenant"]].append(r)

    tokens, samples, suppressed, iterations = [], {}, {}, Counter()
    for p in points:
        if p["type"] == "Metric":
            continue
        require(p["type"] == "Point", "unknown record")
        metric = p["metric"]
        require(metric != "dropped_iterations", "dropped iteration")
        if metric not in ("http_reqs", "vc4_data_ms", "vc4_suppressed", "iterations"):
            require(not metric.startswith("vc4_"), "unknown custom metric")
            continue
        data = p["data"]
        tags, value, when = data["tags"], data["value"], stamp(data["time"])
        if metric != "vc4_data_ms":
            require(type(value) is int and value == 1, "invalid counter point")
        if metric == "http_reqs" and tags["name"] == "token":
            require(tags["method"] == "POST" and tags["status"] == "200"
                    and not tags.get("scenario") and when < epoch, "setup HTTP")
            tokens.append(when)
            continue
        name = tags["scenario"]
        require(name in PLAN and epoch <= when < epoch+1510000, "unknown or mistimed scenario")
        tenant, slots = PLAN[name]
        if metric == "iterations":
            iterations[name] += 1
        elif metric == "http_reqs":
            require(tags["name"] == "data" and tags["method"] == "GET" and tags["status"] == "200",
                    "incorrect HTTP")
            http[name].append(when)
        else:
            i, slot = number(tags["iteration"]), number(tags["slot"])
            require(number(tags["tenantIndex"]) == tenant, "scenario tenant")
            if metric == "vc4_suppressed":
                require(tags["reason"] == "endpoint" and i == len(slots) and slot == slots.stop
                        and name not in suppressed and abs(when-epoch-slot*1000) <= 1000, "invalid suppression")
                suppressed[name] = dict(iteration=i, slot=slot, observedMs=when)
                continue
            key = (name, i)
            require(i < len(slots) and slot == slots[i] and key not in samples, "unexpected or duplicate GET")
            require(tags["code"] == "200" and tags["valid"] == "true" and type(value) in (int, float)
                    and math.isfinite(value) and value >= 0, "incorrect response or duration")
            start, end = number(tags["started"]), number(tags["ended"])
            skew = start-epoch-slot*1000
            require(0 <= skew <= 1000 and (start < epoch+600000) == (slot < 600)
                    and start < epoch+1500000 and 0 <= end-start <= 5100 and end <= when, "request timing")
            samples[key] = dict(scenario=name, iteration=i, slot=slot, tenant=tenant,
                                started=start, ended=end, skewMs=skew)

    # setup() obtains tokens serially. HTTP points do not carry a tenant tag.
    require(len(tokens) == 3, "setup count")
    setup = []
    for i, when in enumerate(sorted(tokens)):
        require(ledger[i]["received"] <= when and (i == 2 or when <= ledger[i+1]["received"]),
                "setup chronology")
        setup.append(dict(tenant=i, received=ledger[i]["received"], httpCompleted=when))
    require(samples.keys() == EXPECTED and sum(map(len, http.values())) == 2070, "missing samples or HTTP count")
    require(iterations == Counter({n: len(slots)+int(n in suppressed) for n, (_, slots) in PLAN.items()}),
            "iteration/suppression mismatch")

    used_receiver, used_http = set(), set()
    for (name, _), row in samples.items():
        start, end = row["started"], row["ended"]
        candidates = received[row["tenant"]]
        r = candidates[unique(candidates, lambda x: start <= x["received"] <= end, "missing or ambiguous receiver")]
        j = unique(http[name], lambda t: start <= t <= end, "missing or ambiguous HTTP")
        require(r["seq"] not in used_receiver and (name, j) not in used_http
                and r["received"] <= http[name][j], "reused or inverted match")
        used_receiver.add(r["seq"])
        used_http.add((name, j))
        row.update(receiverSeq=r["seq"], received=r["received"], httpCompleted=http[name][j])
    return report(list(samples.values()), suppressed, setup)


def check(folder):
    m = load(folder/"manifest.json")
    project = m["project"]
    require(re.fullmatch("vc4f-[0-9a-f]{32}", project) and project == folder.name
            and m["tenants"] == [project+"-"+str(i) for i in range(3)]
            and m["protocol"] == 2 and m["profile"] == "full"
            and m["hashes"] == inputs(folder/"inputs") == load(folder/"inputs.json")
            and m == dict(load(folder/"plan.json"), containers=m["containers"], network=m["network"]),
            "full manifest")
    ready, before, runtime = (
        load(folder/"ready.json"), load(folder/"pre-stop.json"), load(folder/"runtime.json"))
    epoch = m["epochMs"]
    require(20000 <= epoch-ready["atMs"] <= 130000 and before["atMs"] >= epoch+1500000,
            "readiness or completion window")
    for sample in (ready, before):
        app = sample["receiver"]
        require(app["id"] == m["containers"]["app"] and app["image"] == IMAGES["app"][1]
                and app["status"] == "running" and app["health"] == "healthy"
                and app["restarts"] == 0 and app["oom"] is False, "receiver readiness")
    require(len(set(m["containers"].values())) == 2 and set(runtime) == set(m["containers"]) == set(IMAGES),
            "container identity")
    provision = load(folder/"provision.json")
    require(provision["project"] == project and not provision["errors"]
            and provision["network"] == m["network"] and re.fullmatch("[0-9a-f]{64}", m["network"]),
            "provisioning identity")
    for service, (ref, image) in IMAGES.items():
        state = runtime[service]
        created = provision["containers"][service]
        require(created["id"] == m["containers"][service] and created["image"] == image
                and created["status"] == "created", "provisioned container")
        require(m["images"][service] == dict(ref=ref, id=image) and state["image"] == image
                and state["id"] == m["containers"][service] and re.fullmatch("[a-f0-9]{64}", state["id"])
                and state["status"] == "exited" and state["exit"] == state["restarts"] == 0
                and state["oom"] is False, "runtime provenance")
    return verify(epoch, records(folder/"receiver/ledger.ndjson"), records(folder/"samples/raw.ndjson"))


def replay(folder):
    receipt = load(folder/"receipt.json")
    require(receipt["valid"] is True and receipt["hashes"] == {
        p.relative_to(folder).as_posix(): digest(p) for p in folder.rglob("*")
        if p.is_file() and p != folder/"receipt.json"
    }, "failed or altered repetition")
    result = check(folder)
    require(result == load(folder/"result.json"), "replay mismatch")
    return result


if __name__ == "__main__":
    result = replay(Path(sys.argv[1]))
    print("PASS: 2070 independently matched requests,", len(result["suppressed"]), "suppressions")
    for key in ("training", "measurement", "cycles", "burstEntry", "final"):
        print(key, result[key])

"""Pure validation and reporting. All durations are milliseconds unless marked seconds."""
import json
import math
import statistics
from datetime import datetime, timezone
from pathlib import Path
from uuid import UUID

# Protocol 3 reads v3 forecast evidence. Use the original harness for protocol 2 attempts.
PROTOCOL = 3
CFG = json.loads(Path(__file__).with_name("workload.json").read_text())
MODES = ("cache-disabled", "cache-aside", "predictive-warming")
SOURCES = ("REQUEST_BYPASS", "REQUEST_CACHE_ASIDE", "REQUEST_OUTAGE", "PREDICTIVE")
CYCLE = sum(part["seconds"] for part in CFG["segments"])
TRAIN = CFG["trainingCycles"] * CYCLE
WINDOW = CFG["measuredCycles"] * CYCLE
END = TRAIN + WINDOW
BASELINE = TRAIN - 3
PAIR_DELAY = 0.15
WAKE_LIMIT = 2
HTTP_TIMEOUT = 0.6
DIAGNOSTICS = {cycle * CYCLE + offset for cycle in range(CFG["trainingCycles"], END // CYCLE)
               for offset in (57, 118, 131)}
HISTORY = sorted(set(range(5, END, 5)) | DIAGNOSTICS | {BASELINE})


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def schedule():
    offset = 0
    for cycle in range(CFG["trainingCycles"] + CFG["measuredCycles"]):
        for part in CFG["segments"]:
            yield (cycle, part["name"]), range(offset, offset + part["seconds"], 60 // part["perMinute"])
            offset += part["seconds"]


SLOTS = {second: key for key, slots in schedule() for second in slots}
MEASURED = sum(s >= TRAIN for s in SLOTS) * CFG["tenants"]
SCENARIOS = {f"t{tenant}_c{cycle}_{segment}": slots for (cycle, segment), slots in schedule()
             for tenant in range(CFG["tenants"])}


def stamp(value):
    dt = datetime.fromisoformat(value.replace("Z", "+00:00"))
    require(dt.tzinfo == timezone.utc, "timestamp is not UTC")
    return dt.timestamp() * 1000


def counters(snapshot, tenant, warm, *, drained=True):
    require(snapshot["schemaVersion"] == 1 and type(snapshot["schemaVersion"]) is int, "schema")
    require(snapshot["tenantId"] == tenant and snapshot["warmingEnabled"] is warm, "identity or mode")
    UUID(snapshot["processId"])
    stamp(snapshot["capturedAtUtc"])
    require(set(snapshot["origin"]) == set(SOURCES), "origin groups")
    result = {k: snapshot["cache"][k] for k in ("hits", "misses")}
    for name, group in [*snapshot["origin"].items(), ("warming", snapshot["warming"])]:
        good = "writeSuccesses" if name == "warming" else "successes"
        for field in ("attempts", good, "failures", "inFlight"):
            value = group[field]
            require(type(value) is int and value >= 0, "counter type")
            if field != "inFlight":
                result[name + "." + field] = value
        require(group["attempts"] == group[good] + group["failures"] + group["inFlight"], "invariant")
        if drained:
            require(group["inFlight"] == 0, "outstanding work")
    require(all(type(v) is int and v >= 0 for v in result.values()), "cache counter")
    return result


def boundary(pair, ids, warm):
    require(len(pair) == 2 and all(set(batch) == set(ids) for batch in pair), "incomplete boundary")
    require(len({s["processId"] for b in pair for s in b.values()}) == 1, "restart")
    out = {}
    for tenant in ids:
        a, b = (batch[tenant] for batch in pair)
        out[tenant] = counters(b, tenant, warm)
        require(counters(a, tenant, warm) == out[tenant], "unstable counters")
        require(stamp(a["capturedAtUtc"]) <= stamp(b["capturedAtUtc"]), "clock regression")
    return out


def deltas(start, end, ids, mode):
    warm = mode == MODES[2]
    before, after = (boundary(pair, ids, warm) for pair in (start, end))
    require(start[0][ids[0]]["processId"] == end[0][ids[0]]["processId"], "restart")
    result = {}
    for tenant in ids:
        diff = {k: value - before[tenant][k] for k, value in after[tenant].items()}
        require(all(v >= 0 for v in diff.values()), "counter reset")
        result[tenant] = diff
    return result


def read_raw(path):
    samples, drops, suppressed = [], [0, 0], []
    with path.open(encoding="utf8") as stream:
        for line in stream:
            point = json.loads(line)
            if point["type"] != "Point":
                continue
            data = point["data"]
            if point["metric"] == "dropped_iterations":
                require(type(data["value"]) is int and data["value"] >= 0, "invalid drops")
                scenario = data["tags"]["scenario"]
                require(scenario in SCENARIOS, "unknown drop scenario")
                drops[int(SCENARIOS[scenario][0] >= TRAIN)] += data["value"]
            if point["metric"] in ("vc4_data_ms", "vc4_suppressed"):
                tags = data["tags"]
                identity = dict(scenario=tags["scenario"])
                for key, tag in (("tenant", "tenantIndex"), ("iteration", "iteration"), ("slot", "slot")):
                    value = tags[tag]
                    require(isinstance(value, str) and value.isascii() and value.isdecimal()
                            and str(int(value)) == value, "invalid execution index")
                    identity[key] = int(value)
                if point["metric"] == "vc4_suppressed":
                    require(type(data["value"]) is int and data["value"] == 1, "invalid suppression")
                    require(identity["scenario"] in SCENARIOS and tags["reason"] in ("endpoint", "unexpected"),
                            "unknown suppression identity")
                    suppressed.append(dict(identity, reason=tags["reason"]))
                    continue
                require(tags["valid"] in ("true", "false"), "body validation missing")
                samples.append(dict(identity,
                                    started=int(tags["started"]), ended=int(tags["ended"]),
                                    status=int(tags["code"]), valid=tags["valid"] == "true",
                                    ms=float(data["value"])))
    return samples, drops, suppressed


def ratio(a, b, scale=1):
    return scale * a / b if b else None


def percentile(ordered, p):
    return ordered[math.ceil(len(ordered) * p / 100) - 1] if ordered else None


def requests(rows, scheduled, seconds):
    success = sorted(r["ms"] for r in rows if r["status"] == 200 and r["valid"])
    errors = sum(r["status"] not in (0, 200) for r in rows)
    limited = sum(r["status"] == 429 for r in rows)
    return dict(scheduled=scheduled, attempted=len(rows), successful=len(success),
                failed=len(rows) - len(success), httpErrors=errors, http429=limited,
                transport=sum(r["status"] == 0 for r in rows),
                incorrect=sum(r["status"] == 200 and not r["valid"] for r in rows),
                offeredRps=ratio(scheduled, seconds), successfulRps=ratio(len(success), seconds),
                httpErrorPct=ratio(errors, len(rows), 100), http429Pct=ratio(limited, len(rows), 100),
                **{f"p{p}Ms": percentile(success, p) for p in (50, 95, 99)})


def origin_metrics(diff, successes, mode):
    attempts = [diff[s + ".attempts"] for s in SOURCES]
    hits, misses = diff["hits"], diff["misses"]
    writes, warms = diff["warming.writeSuccesses"], diff["warming.attempts"]
    return dict(hits=hits, misses=misses,
                hitPct=None if mode == MODES[0] else ratio(hits, hits + misses, 100),
                originAttempts=sum(attempts), originSuccesses=sum(diff[s + ".successes"] for s in SOURCES),
                originFailures=sum(diff[s + ".failures"] for s in SOURCES),
                requestOrigins=sum(attempts[:3]), predictiveOrigins=attempts[3],
                originsPerSuccess=ratio(sum(attempts), successes),
                requestOriginsPerSuccess=ratio(sum(attempts[:3]), successes),
                predictiveOriginsPerSuccess=ratio(attempts[3], successes),
                warmingAttempts=warms, writes=writes, warmingSuccessPct=ratio(writes, warms, 100))


def reconciles(values, count, mode):
    """Only for intervals bounded by drained, stable snapshots (or fresh process zero)."""
    hits, misses = values["hits"], values["misses"]
    bypass, aside, outage, predictive = (values[s + ".attempts"] for s in SOURCES)
    writes = values["warming.writeSuccesses"]
    if (hits + misses != count or outage or values["warming.failures"]
            or any(values[s + ".failures"] for s in SOURCES)
            or predictive != writes or (mode != MODES[2] and predictive)):
        return False
    if mode == MODES[0]:
        return hits == aside == 0 and bypass == count
    # Followers and second reads need no fetch. With a healthy isolated cache,
    # a miss still needs some producer in this interval, possibly a warmer.
    return bypass == 0 and aside <= misses and (not misses or aside + writes > 0)


def valid_identity(row, endpoint=False):
    name, i = row["scenario"], row["iteration"]
    slots = SCENARIOS.get(name)
    if not slots or not name.startswith(f"t{row['tenant']}_") or type(i) is not int:
        return False
    if endpoint:
        return i == len(slots) and row["slot"] == slots.stop
    return 0 <= i < len(slots) and row["slot"] == slots[i]


def evaluate(meta, rows, drops, start, end, predictions, suppressed=()):
    ids, mode, epoch = meta["tenants"], meta["mode"], meta["epochMs"]
    require(len(set(ids)) == len(ids) == CFG["tenants"] and mode in MODES and epoch % 60000 == 0, "plan")
    diff = deltas(start, end, ids, mode)
    train = [r for r in rows if r["slot"] < TRAIN]
    measured = [r for r in rows if r["slot"] >= TRAIN]
    summary = requests(measured, MEASURED, WINDOW)
    training = requests(train, len(SLOTS) * len(ids) - MEASURED, TRAIN)
    issues = []
    training["dropped"], summary["dropped"] = drops
    for phase in (training, summary):
        phase["dropPct"] = ratio(phase["dropped"], phase["scheduled"], 100)
        phase["transportPct"] = ratio(phase["transport"], phase["attempted"], 100)
        phase["incorrectPct"] = ratio(phase["incorrect"], phase["attempted"], 100)
        phase["failedPct"] = ratio(phase["failed"], phase["attempted"], 100)
        phase["initiatedRps"] = ratio(phase["attempted"], TRAIN if phase is training else WINDOW)
    if any(drops):
        issues.append("dropped iterations")
    if any(not valid_identity(r) for r in rows):
        issues.append("execution identity")
    if (any(r["reason"] != "endpoint" or not valid_identity(r, endpoint=True) for r in suppressed)
            or len({r["scenario"] for r in suppressed}) != len(suppressed)):
        issues.append("unexpected suppression")
    expected = {(i, slot) for i in range(len(ids)) for slot in SLOTS}
    actual = {(r["tenant"], r["slot"]) for r in rows}
    if len(rows) != len(expected) or actual != expected:
        issues.append("arrival distribution")
    if summary["failed"] or training["failed"]:
        issues.append("response failure")
    for r in rows:
        require(math.isfinite(r["ms"]) and r["ms"] >= 0, "invalid latency")
        if (not epoch <= r["started"] < epoch + END * 1000
                or r["started"] < epoch + 1000 * r["slot"]
                or abs(r["started"] - epoch - 1000 * r["slot"]) > CFG["maxSkewMs"]
                or not 0 <= r["ended"] - r["started"] <= 1000 * CFG["timeoutSeconds"] + 100
                or (r["slot"] < TRAIN) != (r["started"] < epoch + TRAIN * 1000)):
            issues.append("timing")
            break
    for i in range(len(ids)):
        times = sorted(r["started"] for r in rows if r["tenant"] == i)
        if any(b - a < 60000 for a, b in zip(times, times[100:])):
            issues.append("rate window")
    for pair, group, target, deadline in [(start, train, BASELINE, TRAIN),
                                          (end, measured, END, END + CFG["drainSeconds"])]:
        times = [stamp(batch[t]["capturedAtUtc"]) for batch in pair for t in ids]
        require(times == sorted(times) and times[0] >= epoch + target * 1000, "boundary schedule")
        # Serial batches with a pause between them. Allow 1 ms for timestamp precision.
        require(times[len(ids)] - times[len(ids)-1] >= PAIR_DELAY * 1000 - 1, "boundary spacing")
        require(max((r["ended"] for r in group), default=epoch) <= min(times)
                and max(times) < epoch + deadline * 1000, "boundary overlap")
    if measured:
        require(max(stamp(s["capturedAtUtc"]) for s in start[1].values()) <=
                min(r["started"] for r in measured), "late start")
    summary.update(origin_metrics({k: sum(d[k] for d in diff.values()) for k in diff[ids[0]]},
                                  summary["successful"], mode))
    activation = []
    for tenant in ids:
        d = diff[tenant]
        count = MEASURED // len(ids)
        stats = origin_metrics(d, count, mode)
        initial = counters(start[0][tenant], tenant, mode == MODES[2])
        if (not reconciles(initial, training["scheduled"] // len(ids), mode)
                or not reconciles(d, count, mode)):
            issues.append("counter reconciliation")
        if mode == MODES[2]:
            hits = predictions[tenant]
            activation.append(dict(eligible=hits["eligible"], matched=hits["matched"], writes=stats["writes"]))
            if not stats["writes"]:
                issues.append("predictive non-execution")
            elif not 0 < hits["matched"] <= min(hits["eligible"], stats["writes"]):
                issues.append("unconfirmed warming")
    summary["maxStartSkewMs"] = max((abs(r["started"] - epoch - r["slot"] * 1000)
                                     for r in measured), default=None)
    summary["drainMs"] = max(0, max((r["ended"] for r in measured), default=0) - epoch - END * 1000)
    first = [r for r in measured if 120 <= r["slot"] % CYCLE < 130]
    return dict(valid=not issues, reasons=sorted(set(issues)), droppedAllPhases=sum(drops),
                suppressed=list(suppressed), missingArrivals=len(expected - actual),
                duplicateArrivals=len(rows) - len(actual), unexpectedArrivals=len(actual - expected),
                tenantDeltas=[diff[t] for t in ids],
                training=training, measurement=summary, activation=activation,
                burstEntry=requests(first, 90, 30))


def aggregate(runs):
    """Only validated runs contribute to statistics. Retain all attempt outcomes separately."""
    groups, paired = {}, []
    for mode in MODES:
        rows = [r["measurement"] for r in runs if r["mode"] == mode and r["valid"]]
        groups[mode] = {}
        for key in rows[0] if rows else []:
            values = [row[key] for row in rows if row[key] is not None]
            groups[mode][key] = (dict(median=statistics.median(values), minimum=min(values),
                                      maximum=max(values)) if values else None)
    for round_id in (1, 2, 3):
        by_mode = {r["mode"]: r["measurement"] for r in runs if r["round"] == round_id and r["valid"]}
        for baseline, candidate in zip(MODES, MODES[1:]):
            if baseline in by_mode and candidate in by_mode:
                a, b = by_mode[baseline], by_mode[candidate]
                changes = {}
                for k in ("p50Ms", "p95Ms", "p99Ms", "originAttempts", "requestOrigins"):
                    changes[k] = dict(delta=b[k] - a[k], pct=ratio(b[k] - a[k], a[k], 100))
                paired.append(dict(round=round_id, baseline=baseline, candidate=candidate, changes=changes))
    return dict(perRunMedianAndRange=groups, paired=paired, attempts=runs)

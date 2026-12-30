"""Internal network collector. Never output response bodies or request headers to logs."""
import hashlib
import http.client
import json
import os
import time
from pathlib import Path

from analysis import (END, TRAIN, CFG, BASELINE, DIAGNOSTICS, HISTORY, HTTP_TIMEOUT,
                      PAIR_DELAY, WAKE_LIMIT, boundary, require, deltas)

OUT = Path("/evidence")


def save(name, obj):
    with (OUT / name).open("x", encoding="utf8") as f:
        json.dump(obj, f, allow_nan=False)
        f.flush()
        os.fsync(f.fileno())


def get(route, tenant):
    conn = http.client.HTTPConnection("app", 8080, timeout=HTTP_TIMEOUT)
    try:
        conn.request("GET", "/api/dashboard/" + route + "?tenantId=" + tenant,
                     headers={"X-Ops-Key": os.environ["VC_OPS"]})
        response = conn.getresponse()
        require(response.status == 200, "operational endpoint rejected request")
        return json.loads(response.read(65536))
    finally:
        conn.close()


def batch(ids):
    return {t: get("benchmark-metrics", t) for t in ids}


def stable(ids, warm, deadline):
    for _ in range(4):
        if time.time() >= deadline:
            break
        try:
            first = batch(ids)
            time.sleep(PAIR_DELAY)
            pair = [first, batch(ids)]
            boundary(pair, ids, warm)
            require(time.time() < deadline, "late snapshot")
            return pair
        except (OSError, http.client.HTTPException, ValueError):
            time.sleep(0.1)
    raise ValueError("no stable boundary")


def forecasts(ids, folder):
    for tenant in ids:
        digest = hashlib.sha256()
        for part in (tenant.encode(), b"/api/data"):
            digest.update(len(part).to_bytes(4, "big") + part)
        path = folder / (digest.hexdigest() + "-forecast.json")
        if path.is_file():
            data = json.loads(path.read_text(encoding="utf8"))
            require(data["tenant_id"] == tenant and data["endpoint"] == "/api/data", "forecast identity")
            yield data


def main():
    ids = os.environ["VC_TENANTS"].split(",")
    warm = os.environ["VC_WARM"] == "true"
    base = int(os.environ["VC_START"]) / 1000
    folder = Path("/forecast")
    require(time.time() < base and not list(folder.glob("*-forecast.json")), "unclean start")
    time.sleep(max(0, base - time.time()))
    seen = {}
    with (OUT / "history.ndjson").open("x", encoding="utf8") as f:
        for second in [*HISTORY, END]:
            time.sleep(max(0, base + second - time.time()))
            require(time.time() < base + second + WAKE_LIMIT, "collector interrupted")
            if second == BASELINE:
                start = stable(ids, warm, base + TRAIN)
                save("start.json", start)
            if second == END:
                finish = stable(ids, warm, base + END + CFG["drainSeconds"])
                save("end.json", finish)
                break
            item = dict(second=second, forecasts=[])
            if second in DIAGNOSTICS:
                item["snapshots"] = batch(ids)
            for data in forecasts(ids, folder):
                tenant = data["tenant_id"]
                if seen.get(tenant) != data["generated_at"]:
                    item["forecasts"].append(data)
                    seen[tenant] = data["generated_at"]
            f.write(json.dumps(item, allow_nan=False) + "\n")
            f.flush()
    save("events.json", {t: get("warming-events", t) for t in ids})
    deltas(start, finish, ids, "predictive-warming" if warm else "cache-aside")


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        raise SystemExit("Collector failed: " + type(exc).__name__) from None

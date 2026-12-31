"""Disposable fixtures only. No private experiment, Docker or network required."""
import copy
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import verify_results as v


CFG = v.load(Path(__file__).resolve().parents[1] / "workload.json")


def samples(epoch):
    rows, endpoints = [], []
    for cycle in range(5):
        for segment, offsets in (("quietA", range(0, 120, 10)), ("burst", range(120, 240)),
                                 ("quietB", range(240, 300, 10))):
            for tenant in range(3):
                scenario = f"t{tenant}_c{cycle}_{segment}"
                for iteration, offset in enumerate(offsets):
                    slot = cycle * 300 + offset
                    started = epoch + slot * 1000 + 23
                    rows.append(dict(scenario=scenario, tenant=tenant, slot=slot, iteration=iteration,
                                     started=started, ended=started+10, ms=10.0, status=200, valid=True))
                endpoints.append(dict(scenario=scenario, tenant=tenant, iteration=len(offsets),
                                      slot=cycle*300 + offsets.stop, reason="endpoint"))
    return rows, endpoints


def expected_phases():
    # Literal wire-format fixture for constant 10 ms requests.
    entry = dict(scheduled=90, attempted=90, successful=90, failed=0, httpErrors=0, http429=0,
                 transport=0, incorrect=0, offeredRps=3.0, successfulRps=3.0,
                 httpErrorPct=0.0, http429Pct=0.0, p50Ms=10.0, p95Ms=10.0, p99Ms=10.0)
    training = dict(entry, scheduled=828, attempted=828, successful=828, offeredRps=1.38,
                    successfulRps=1.38, initiatedRps=1.38, dropped=0, dropPct=0.0,
                    transportPct=0.0, incorrectPct=0.0, failedPct=0.0)
    measurement = dict(training, scheduled=1242, attempted=1242, successful=1242,
                       maxStartSkewMs=23, drainMs=0)
    return dict(training=training, measurement=measurement, burstEntry=entry)


def counters(n, misses, warm):
    c = dict.fromkeys(v.counter_keys(), 0)
    source = "REQUEST_BYPASS" if n == misses else "REQUEST_CACHE_ASIDE"
    c.update(hits=n-misses, misses=misses)
    for field in ("attempts", "successes"):
        c[source + "." + field] = misses
        c["PREDICTIVE." + field] = warm
    c["warming.attempts"] = c["warming.writeSuccesses"] = warm
    return c


def fixture(i):
    p = v.PLAN[i]
    epoch = 1798655280000 + i * 1620000
    rows, endpoints = samples(epoch)
    disabled, warm = p["mode"] == v.MODES[0], p["mode"] == v.MODES[2]
    base = counters(276, 276 if disabled else 6, 0)
    misses = 414 if disabled else (7 + int(i >= 6) if not warm else 6)
    diff = counters(414, misses, 3 if warm else 0)
    final = {k: diff[k] + base[k] for k in base}
    opportunities = [dict(spike=s, event=s-30, generatedMs=(s-60)*1000)
                     for s in (720, 1020, 1320)] if warm else []
    window = dict(hits=11, misses=0, requestOrigins=0, preBurstWrites=int(warm))
    data = dict(attempt=p["attempt"], epochMs=epoch,
                setup={"200": 3, "1100": 4, "1212": 5 if i in (4, 7) else 6},
                tenants=[dict(baseline=base, final=final, opportunities=opportunities,
                              windows=[window]*3) for _ in range(3)])
    suppressed = endpoints[:31 if i < 5 else 30]
    phases = expected_phases()
    phases["measurement"].update(v.origins([diff]*3, p["mode"]))
    result = dict(**p, **phases, valid=True, reasons=[], droppedAllPhases=0, missingArrivals=0,
                  duplicateArrivals=0, unexpectedArrivals=0, tenantDeltas=[diff]*3,
                  activation=[dict(eligible=3, matched=3, writes=3)]*3 if warm else [],
                  burstDiagnostics=[dict(tenant=t, burst=b, **window)
                                    for t in range(3) for b in (1, 2, 3)], suppressed=suppressed)
    return rows, data, result


class Publication(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()

    def test_independent_burst_schema_and_ranks(self):
        rows, _ = samples(0)
        # The three ten-second entry windows contain 1..90 ms in descending order.
        latency = 90
        for row in rows:
            if any(start <= row["slot"] < start+10 for start in (720, 1020, 1320)):
                row.update(ms=float(latency), ended=row["started"] + latency)
                latency -= 1
        self.assertEqual(latency, 0)
        expected = expected_phases()
        expected["burstEntry"].update(p50Ms=45.0, p95Ms=86.0, p99Ms=90.0)
        # 1,152 other measured values are 10 ms. Ranks 1,180 and 1,230
        # therefore select values 28 and 78 from the 90 entry values.
        expected["measurement"].update(p95Ms=28.0, p99Ms=78.0)
        actual = v.replay(rows, CFG, 0, [])
        self.assertEqual(actual["training"], expected["training"])
        self.assertEqual(actual["measurement"], expected["measurement"])
        self.assertEqual(set(actual["burstEntry"]), set(expected["burstEntry"]))
        self.assertEqual(actual["burstEntry"], expected["burstEntry"])

    def test_independent_origin_and_range_values(self):
        actual = v.origins([counters(414, m, 3) for m in (6, 5, 6)], "predictive-warming")
        self.assertEqual(actual, dict(hits=1225, misses=17, hitPct=122500/1242,
            originAttempts=26, originSuccesses=26, originFailures=0, requestOrigins=17,
            predictiveOrigins=9, originsPerSuccess=26/1242, requestOriginsPerSuccess=17/1242,
            predictiveOriginsPerSuccess=9/1242, warmingAttempts=9, writes=9, warmingSuccessPct=100.0))
        self.assertEqual(v.ranges([dict(ms=x, rate=None) for x in (18, 1, 3)]),
                         dict(ms=dict(minimum=1, median=3, maximum=18), rate=None))

    def test_duplicate_json_keys(self):
        with self.assertRaises(ValueError):
            v.decode('{"nested":{"x":1,"x":1}}')

    def test_nonfinite(self):
        for token in ("NaN", "-Infinity", "Infinity", "1e999"):
            with self.assertRaises(ValueError):
                v.decode(token)

    def test_security(self):
        for text in ("eyJabc.abcdefgh.abcdefgh", "authorization", "Bearer fake", "password",
                     "X-Ops-Key", "api_key", "D:/Users/example", "/home/test", "a@b.test",
                     "synthetic-value"):
            with self.assertRaises(ValueError) as error:
                v.scan({"x": [text]}, ["synthetic-value"])
            self.assertNotIn(text, str(error.exception))

    def test_inventory(self):
        path = self.root / "safe.json"
        v.create(path, {"a": 1})
        hashes = v.inventory(self.root, {"safe.json"})
        v.verify_inventory(self.root, {"safe.json"}, hashes)
        with self.assertRaises(FileExistsError):
            v.create(path, {})
        for bad in ("../escape", "/root", "C:/invalid", "a\\b", "./a"):
            with self.assertRaises(ValueError):
                v.inventory(self.root, {bad})
        with self.assertRaises(ValueError):
            v.verify_inventory(self.root, {"safe.json"}, {**hashes, "extra": "bad"})
        path.write_bytes(b"changed")
        with self.assertRaises(ValueError):
            v.verify_inventory(self.root, {"safe.json"}, hashes)

    def test_link_and_extra_directory(self):
        (self.root / "extra").mkdir()
        with self.assertRaises(ValueError):
            v.directory(self.root, set())
        a = self.root / "one"
        a.touch()
        os.link(a, self.root / "two")
        with self.assertRaises(ValueError):
            v.safe(a)
        # Windows symlink creation can require elevated privileges.
        with patch.object(v.stat, "S_ISLNK", return_value=True):
            with self.assertRaises(ValueError):
                v.safe(self.root)

    def test_percentile_and_null(self):
        self.assertEqual(v.percentile(list(range(1, 91)), 99), 90)
        self.assertEqual(v.percentile(list(range(1, 1243)), 95), 1180)
        self.assertIsNone(v.change(0, 2))
        self.assertIsNone(v.change(None, 1))
        self.assertIsNone(v.change(4, None))

    def test_paired_not_group_medians(self):
        runs = []
        for p in v.PLAN:
            i = p["round"]-1
            value = ([1, 10, 100] if p["mode"] == v.MODES[0] else [2, 100, 50])[i]
            values = dict.fromkeys((*v.PERCENTILES, "requestOrigins", "originAttempts"), value)
            values["hitPct"] = None
            runs.append(dict(**p, training=values, measurement=values, burstEntry=values))
        _, _, pairs = v.comparisons(runs, [{}]*9)
        first = pairs["cache-aside vs cache-disabled"]
        self.assertEqual([x["p50Ms"] for x in first["rounds"]], [100, 900, -50])
        self.assertEqual(first["summary"]["p50Ms"]["median"], 100)
        self.assertNotEqual(v.change(10, 50), 100)

    def test_attempt_rejections(self):
        rows, data, result = fixture(2)
        v.verify_run(v.PLAN[2], rows, CFG, data, result)
        for bad in (dict(valid=False), dict(attempt="wrong"), dict(reasons=["corrupt"]),
                    dict(extra=1), dict(measurement={**result["measurement"], "extra": 0}),
                    dict(activation=[]), dict(droppedAllPhases=1)):
            with self.assertRaises(ValueError):
                v.verify_run(v.PLAN[2], rows, CFG, data, {**result, **bad})
        for key in ("setup", "tenants"):
            with self.assertRaises(ValueError):
                v.verify_run(v.PLAN[2], rows, CFG, {**data, key: {}}, result)
        altered = copy.deepcopy(data)
        altered["tenants"][0]["baseline"]["hits"] += 1
        with self.assertRaises(ValueError):
            v.verify_run(v.PLAN[2], rows, CFG, altered, result)

    def test_missing_duplicate_and_unsafe_rows(self):
        rows, endpoints = samples(0)
        for bad in (rows[1:], rows + rows[:1]):
            with self.assertRaises(ValueError):
                v.replay(bad, CFG, 0, [])
        for change in (dict(extra=0), dict(ms=float("nan")), dict(tenant=1), dict(valid=False),
                       dict(started=-1), dict(status=429), dict(iteration=True)):
            with self.assertRaises(ValueError):
                v.replay([{**rows[0], **change}] + rows[1:], CFG, 0, [])
        with self.assertRaises(ValueError):
            v.replay(rows, CFG, 0, [{**endpoints[0], "reason": "unexpected"}])

    def test_manifest_identity(self):
        with self.assertRaises(ValueError):
            v.manifest({"commit": "different"})
        env = {"workload": CFG}
        with patch.object(v, "ENVIRONMENT", v.fingerprint(env)):
            for change in (dict(complete=False), dict(experiment="bad"), dict(kind="pilot")):
                with self.assertRaises(ValueError):
                    v.calculate({**v.manifest(env), **change}, {}, {}, [])

    def test_accepted_pair_gate(self):
        with self.assertRaises(ValueError):
            v.audit_pairs({})

    def test_public_package(self):
        # Synthetic counts reproduce the accepted origin totals without using real samples.
        root = self.root / v.EXPERIMENT
        folder = root / ("a"*32)
        folder.mkdir(parents=True)
        env = {"workload": CFG}
        runs, training, evidence, observations = [], [], [], {}
        for i, p in enumerate(v.PLAN):
            rows, data, result = fixture(i)
            # Distribute 66 conventional and 53 predictive request origins.
            if i in (2, 4, 6):
                direction = 1 if i == 6 else -1
                tenant = data["tenants"][0]
                tenant["final"] = tenant["final"].copy()
                diff = result["tenantDeltas"][0].copy()
                result["tenantDeltas"][0] = diff
                for c in (tenant["final"], diff):
                    c["hits"] -= direction
                    for k in ("misses", "REQUEST_CACHE_ASIDE.attempts", "REQUEST_CACHE_ASIDE.successes"):
                        c[k] += direction
                result["measurement"].update(v.origins(result["tenantDeltas"], p["mode"]))
            runs.append(result)
            training.append(v.origins([x["baseline"] for x in data["tenants"]], p["mode"]))
            evidence.append(data)
            observations[p["attempt"]] = rows
            v.create(folder / (p["attempt"] + ".json"), rows)
        comparison = v.comparisons(runs, training)[0]
        with patch.object(v, "ENVIRONMENT", v.fingerprint(env)), patch.object(v, "audit_pairs"):
            meta = v.manifest(env)
            v.create(folder / "manifest.json", meta)
            v.create(folder / "comparison.json", comparison)
            v.create(folder / "checksums.json", v.inventory(folder, v.FILES))
            summary = v.calculate(meta, comparison, observations, evidence)
            original = meta, comparison, observations, summary, ()
            v.verify(root, original, prepare=True)
            (root / "README.md").write_text("Synthetic report")
            with patch.object(v, "private", side_effect=AssertionError):
                self.assertEqual(v.verify(root), summary)
            with self.assertRaises(ValueError):
                v.verify(root, original, prepare=True)
            (root / ("b"*32)).mkdir()
            with self.assertRaises(ValueError):
                v.verify(root)


if __name__ == "__main__":
    unittest.main()

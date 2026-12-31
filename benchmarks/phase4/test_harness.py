"""Synthetic data only. No daemon, application, benchmark executable or historical files."""
from copy import deepcopy
from datetime import datetime, timezone
from pathlib import Path
import json
import tempfile
import unittest
from unittest.mock import patch, Mock

import analysis as a
import collector
import evidence as e
import run_experiment as run
import runtime

EPOCH = 1767268800  # fixed synthetic UTC noon
PROCESS = "00000000-0000-4000-8000-000000000001"
IDS = ["a", "b", "c"]


def iso(epoch):
    return datetime.fromtimestamp(epoch, timezone.utc).isoformat()


def forecast_iso(epoch):
    return datetime.fromtimestamp(epoch, timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def samples(epoch=EPOCH):
    return [dict(tenant=i, slot=second, scenario=name, iteration=a.SCENARIOS[name].index(second),
                 started=(epoch + second)*1000,
                 ended=(epoch + second)*1000+12, status=200, valid=True, ms=12.0)
            for second, (cycle, segment) in a.SLOTS.items() for i in range(3)
            for name in [f"t{i}_c{cycle}_{segment}"]]


def snapshots(ids=IDS, mode=a.MODES[1], epoch=EPOCH, finish=False, warmed=True):
    count = 690 if finish else 276
    writes = int(mode == a.MODES[2] and finish and warmed)
    origins = {k: dict(attempts=0, successes=0, failures=0, inFlight=0) for k in a.SOURCES}
    misses = count if mode == a.MODES[0] else 5 + 4 * finish
    origins[a.SOURCES[int(mode != a.MODES[0])]].update(attempts=misses, successes=misses)
    origins["PREDICTIVE"].update(attempts=writes, successes=writes)
    return [{t: dict(schemaVersion=1, tenantId=t, processId=PROCESS, warmingEnabled=mode == a.MODES[2],
                     capturedAtUtc=iso(epoch + (1501 if finish else 597) + j * 0.2),
                     cache=dict(hits=count-misses, misses=misses), origin=deepcopy(origins),
                     warming=dict(attempts=writes, writeSuccesses=writes, failures=0, inFlight=0))
             for t in ids} for j in range(2)]


def synthetic(path, meta, images, mark):
    ids, mode, epoch = meta["tenants"], meta["mode"], meta["epochMs"] // 1000
    owned = {s: e.fingerprint([meta["project"], s]) for s in e.SERVICES}
    e.write(path / "ownership.json", dict(attempt=meta["attempt"], project=meta["project"], containers=owned))
    (path / "samples").mkdir()
    counters = path / "counters"
    counters.mkdir()
    with (path / "samples/k6-raw.ndjson").open("x") as f:
        for row in samples(epoch):
            tags = dict(tenantIndex=str(row["tenant"]), slot=str(row["slot"]), code="200", valid="true",
                        started=str(row["started"]), ended=str(row["ended"]),
                        scenario=row["scenario"], iteration=str(row["iteration"]))
            f.write(e.encode(dict(type="Point", metric="vc4_data_ms", data=dict(tags=tags, value=12))) + "\n")
    start = snapshots(ids, mode, epoch)
    e.write(counters / "start.json", start)
    e.write(counters / "end.json", snapshots(ids, mode, epoch, True))
    e.write(counters / "events.json", {t: [dict(tenantId=t, endpoint="/api/data", type="predicted",
            time=iso(epoch+700)[11:19])] if mode == a.MODES[2] else [] for t in ids})
    with (counters / "history.ndjson").open("x") as f:
        for sec in range(1, a.END):
            diagnostic = sec >= 600 and sec % 300 in (57, 118, 131)
            if sec % 5 and sec != 597 and not diagnostic:
                continue
            item = dict(second=sec, forecasts=[])
            if sec == 665:
                item["forecasts"] = [dict(schema_version=3, tenant_id=t, endpoint="/api/data", method="rhythm",
                    confidence="high", generated_at=forecast_iso(epoch+665),
                    latest_observed_at=forecast_iso(epoch+660), predicted_spike_at=forecast_iso(epoch+720),
                    current_baseline=4.6, reason=None) for t in ids]
            if diagnostic:
                item["snapshots"] = {t: dict(start[0][t], capturedAtUtc=iso(epoch+sec+i*0.1))
                                     for i, t in enumerate(ids)}
            f.write(e.encode(item) + "\n")
    e.write(path / "runtime.json", {s: dict(containerId=owned[s], project=meta["project"],
            status="exited" if s in ("collector", "k6") else "running",
            restarts=0, exit=0, oom=False) for s in e.SERVICES})
    for s in e.SERVICES:
        (path / (s + ".log")).write_text("synthetic local only")


class AnalysisTests(unittest.TestCase):
    def setUp(self):
        self.rows = samples()
        self.start, self.end = snapshots(), snapshots(finish=True)
        self.meta = dict(tenants=IDS, mode=a.MODES[1], epochMs=EPOCH*1000)

    def evaluate(self, drops=(0, 0)):
        return a.evaluate(self.meta, self.rows, drops, self.start, self.end, {})

    def test_distribution_and_metrics(self):
        result = self.evaluate()
        self.assertTrue(result["valid"])
        self.assertEqual(result["training"]["scheduled"], 828)
        m = result["measurement"]
        self.assertEqual(m["scheduled"], 1242)
        self.assertEqual(m["successfulRps"], 1242/900)
        self.assertEqual(m["originAttempts"], 12)
        self.assertEqual(m["originsPerSuccess"], 12/1242)
        self.assertAlmostEqual(m["hitPct"], 100 * 1230/1242)
        self.assertEqual(result["burstEntry"]["attempted"], 90)

    def test_cache_aside_origin_bounds_both_intervals(self):
        for training, total in ((True, 8), (True, 0), (False, 5), (False, 10)):
            with self.subTest(training=training, total=total):
                self.start, self.end = snapshots(), snapshots(finish=True)
                for batch in self.start if training else self.end:
                    batch["a"]["origin"]["REQUEST_CACHE_ASIDE"].update(attempts=total, successes=total)
                if training:
                    for batch in self.end:
                        batch["a"]["origin"]["REQUEST_CACHE_ASIDE"].update(attempts=total+4, successes=total+4)
                self.assertIn("counter reconciliation", self.evaluate()["reasons"])

    def test_coalesced_misses_and_second_reads(self):
        for batch in self.start + self.end:
            # Additional followers or satisfied second reads leave origin counts unchanged.
            batch["a"]["cache"]["hits"] -= 2
            batch["a"]["cache"]["misses"] += 2
        for batch in self.end:
            batch["a"]["cache"]["hits"] -= 3
            batch["a"]["cache"]["misses"] += 3
        self.assertTrue(self.evaluate()["valid"])

    def test_predictive_write_can_supply_second_read(self):
        mode = self.meta["mode"] = a.MODES[2]
        start, end = snapshots(mode=mode), snapshots(mode=mode, finish=True)
        for batch in end:
            batch["a"]["origin"]["REQUEST_CACHE_ASIDE"].update(attempts=5, successes=5)
        predictions = {t: dict(eligible=1, matched=1) for t in IDS}
        self.assertTrue(a.evaluate(self.meta, self.rows, [0, 0], start, end, predictions)["valid"])
        for batch in end:
            batch["a"]["origin"]["PREDICTIVE"].update(attempts=2, successes=2)
        result = a.evaluate(self.meta, self.rows, [0, 0], start, end, predictions)
        self.assertIn("counter reconciliation", result["reasons"])

    def test_wrong_sources_and_failures_in_each_interval(self):
        for mode, source in ((a.MODES[0], "REQUEST_CACHE_ASIDE"), (a.MODES[1], "REQUEST_BYPASS"),
                             (a.MODES[1], "REQUEST_OUTAGE"), (a.MODES[1], "PREDICTIVE"),
                             (a.MODES[1], "REQUEST_CACHE_ASIDE")):
            for training in (True, False):
                with self.subTest(mode=mode, source=source, training=training):
                    self.meta["mode"] = mode
                    self.start, self.end = snapshots(mode=mode), snapshots(mode=mode, finish=True)
                    for batch in (self.start if training else []) + self.end:
                        s = batch["a"]
                        origin = s["origin"][source]
                        if source == "REQUEST_CACHE_ASIDE" and mode == a.MODES[1]:
                            origin["successes"] -= 1
                            origin["failures"] += 1
                        else:
                            origin.update(attempts=1, successes=1)
                        if source == "PREDICTIVE":
                            s["warming"].update(attempts=1, writeSuccesses=1)
                    self.assertIn("counter reconciliation", self.evaluate()["reasons"])

    def test_boundary_schedule_and_retry_window(self):
        for start, end in ((591, 1500), (597, 1499.9), (599.9, 1500), (597, 1509.9),
                           (597, 1500), (599.75, 1509.75)):
            with self.subTest(start=start, end=end):
                for pair, second in ((self.start, start), (self.end, end)):
                    for j, batch in enumerate(pair):
                        for s in batch.values():
                            s["capturedAtUtc"] = iso(EPOCH + second + j*0.2)
                if (start, end) in ((597, 1500), (599.75, 1509.75)):
                    self.assertTrue(self.evaluate()["valid"])
                else:
                    with self.assertRaisesRegex(ValueError, "boundary"):
                        self.evaluate()

    def test_boundary_serial_order_and_pause(self):
        self.start[0]["a"]["capturedAtUtc"] = iso(EPOCH+597.01)
        with self.assertRaisesRegex(ValueError, "schedule"):
            self.evaluate()
        self.start = snapshots()
        self.start[1]["a"]["capturedAtUtc"] = iso(EPOCH+597.05)
        with self.assertRaisesRegex(ValueError, "spacing"):
            self.evaluate()

    def test_inflight_predictive_work_only_allowed_inside_window(self):
        s = snapshots(mode=a.MODES[2])[0]["a"]
        for group in (s["warming"], s["origin"]["PREDICTIVE"]):
            group.update(attempts=1, inFlight=1)
        a.counters(s, "a", True, drained=False)
        with self.assertRaisesRegex(ValueError, "outstanding"):
            a.counters(s, "a", True)

    def test_nearest_rank_and_zero_denominators(self):
        self.assertEqual([a.percentile(range(1, 101), p) for p in (50, 95, 99)], [50, 95, 99])
        empty = a.requests([], 0, 0)
        for key in ("p50Ms", "p95Ms", "p99Ms", "successfulRps", "httpErrorPct"):
            self.assertIsNone(empty[key])
        self.assertIsNone(a.ratio(1, 0))
        self.assertIsNone(self.evaluate()["measurement"]["warmingSuccessPct"])

    def test_medians_paired_change_and_unfavorable_result(self):
        runs = []
        for i, ms in enumerate((1, 9, 2)):
            for mode in a.MODES:
                row = self.evaluate()["measurement"]
                row["p95Ms"] = ms * (2 if mode == a.MODES[2] else 1)
                runs.append(dict(valid=True, mode=mode, round=i+1, measurement=row))
        out = a.aggregate(runs)
        self.assertEqual(out["paired"][1]["changes"]["p95Ms"]["pct"], 100)
        self.assertEqual(out["perRunMedianAndRange"][a.MODES[1]]["p95Ms"],
                         dict(median=2, minimum=1, maximum=9))

    def test_invalid_dropped_missing_or_duplicate(self):
        self.assertFalse(self.evaluate([0, 1])["valid"])
        self.rows[-1] = self.rows[-2]
        self.assertFalse(self.evaluate()["valid"])
        self.rows.pop()
        self.assertFalse(self.evaluate()["valid"])

    def test_response_errors(self):
        self.rows[-1]["status"] = 429
        self.rows[-2]["status"] = 0
        self.rows[-3]["valid"] = False
        result = self.evaluate()
        self.assertFalse(result["valid"])
        m = result["measurement"]
        self.assertEqual((m["http429"], m["transport"], m["incorrect"]), (1, 1, 1))
        self.assertAlmostEqual(m["httpErrorPct"], 100 / 1242)

    def test_snapshot_rejections(self):
        for field, value in (("schemaVersion", 2), ("tenantId", "other"), ("warmingEnabled", True),
                             ("processId", "invalid")):
            pair = snapshots()
            pair[0]["a"][field] = value
            with self.assertRaises(ValueError):
                a.boundary(pair, IDS, False)
        self.end[1].pop("c")
        with self.assertRaises(ValueError):
            self.evaluate()

    def test_invariant_outstanding_and_instability(self):
        for field in ("attempts", "inFlight", "failures"):
            pair = snapshots()
            origin = pair[0]["a"]["origin"]["REQUEST_BYPASS"]
            origin[field] = 1
            if field == "inFlight":
                origin["attempts"] = 1
            with self.assertRaises(ValueError):
                a.boundary(pair, IDS, False)
        self.start[1]["b"]["cache"]["hits"] += 1
        with self.assertRaises(ValueError):
            self.evaluate()

    def test_restart_and_reset(self):
        for batch in self.end:
            for s in batch.values():
                s["processId"] = PROCESS[:-1] + "2"
        with self.assertRaisesRegex(ValueError, "restart"):
            self.evaluate()
        self.end = snapshots(finish=True)
        for batch in self.end:
            batch["a"]["cache"]["hits"] = 0
        with self.assertRaisesRegex(ValueError, "reset"):
            self.evaluate()

    def test_training_overlap_and_skew(self):
        self.rows[0]["ended"] = self.meta["epochMs"] + 599000
        with self.assertRaisesRegex(ValueError, "overlap"):
            self.evaluate()
        self.rows = samples()
        self.rows[-1]["started"] -= 1500
        self.assertIn("timing", self.evaluate()["reasons"])

    def test_non_execution_remains_visible(self):
        self.meta["mode"] = mode = a.MODES[2]
        result = a.evaluate(self.meta, self.rows, [0, 0], snapshots(mode=mode),
                            snapshots(mode=mode, finish=True, warmed=False),
                            {t: dict(eligible=1, matched=0) for t in IDS})
        self.assertIn("predictive non-execution", result["reasons"])
        self.assertEqual(len(result["activation"]), 3)
        self.assertFalse(result["valid"])

    @patch("collector.time.sleep")
    @patch("collector.batch")
    def test_stability_retries_are_bounded(self, batch, sleep):
        batch.side_effect = TimeoutError()
        with self.assertRaises(ValueError):
            collector.stable(IDS, False, float("inf"))
        self.assertEqual(batch.call_count, 4)


class SchedulingTests(unittest.TestCase):
    def setUp(self):
        self.meta = dict(tenants=IDS, mode=a.MODES[0], epochMs=EPOCH*1000)
        self.rows = samples()
        self.start = snapshots(mode=a.MODES[0])
        self.end = snapshots(mode=a.MODES[0], finish=True)

    def evaluate(self, suppressed=(), drops=(0, 0)):
        return a.evaluate(self.meta, self.rows, drops, self.start, self.end, {}, suppressed)

    def pilot(self, overrun, early):
        # Tenant indices for the three segment endpoints in each pilot cycle.
        pattern = [("12", "012", "2"), ("12", "02", "01"), ("0", "02", "12"),
                   ("2", "02", "012"), ("2", "012", "012")]
        suppressed = []
        for cycle, groups in enumerate(pattern):
            for segment, indices in zip(("quietA", "burst", "quietB"), groups):
                for index in indices:
                    name = f"t{index}_c{cycle}_{segment}"
                    slots = a.SCENARIOS[name]
                    identity = dict(tenant=int(index), scenario=name, iteration=len(slots), slot=slots.stop)
                    if overrun:
                        started = (EPOCH + slots.stop) * 1000
                        self.rows.append(dict(identity, started=started, ended=started+12,
                                              status=200, valid=True, ms=12.0))
                    else:
                        suppressed.append(dict(identity, reason="endpoint"))
        if early:
            for row in self.rows:
                shift = {0: 7, 600: 55, 1500: 120}.get(row["slot"], 6)
                row["started"] -= shift
                row["ended"] -= shift
        # Healthy bypass counters reflect every delivered GET, including excess ones.
        for pair, counts in [(self.start, (278, 279, 281)), (self.end, (699, 698, 703))]:
            if overrun:
                for batch in pair:
                    for tenant, count in zip(IDS, counts):
                        batch[tenant]["cache"]["misses"] = count
                        batch[tenant]["origin"]["REQUEST_BYPASS"].update(attempts=count, successes=count)
        return self.evaluate(suppressed)

    def test_original_failure(self):
        result = self.pilot(True, True)
        self.assertEqual(result["reasons"], ["arrival distribution", "counter reconciliation",
                                             "execution identity", "timing"])
        self.assertEqual([result[k]["attempted"] for k in ("training", "measurement", "burstEntry")],
                         [838, 1262, 93])
        self.assertEqual([d["misses"] for d in result["tenantDeltas"]], [421, 419, 422])
        self.assertEqual((result["duplicateArrivals"], result["unexpectedArrivals"]), (27, 3))

    def test_only_iteration_budget(self):
        self.assertEqual(self.pilot(False, True)["reasons"], ["timing"])

    def test_only_utc_alignment(self):
        # An unsuppressed slot 1500 starts at END after alignment, still outside the window.
        result = self.pilot(True, False)
        self.assertIn("arrival distribution", result["reasons"])
        self.assertIn("counter reconciliation", result["reasons"])
        self.assertIn("timing", result["reasons"])

    def test_both_corrections(self):
        result = self.pilot(False, False)
        self.assertTrue(result["valid"], result)
        self.assertEqual(len(result["suppressed"]), 30)
        self.assertEqual([result[k]["attempted"] for k in ("training", "measurement", "burstEntry")],
                         [828, 1242, 90])
        self.assertEqual([d["misses"] for d in result["tenantDeltas"]], [414]*3)

    def test_valid_suppression_does_not_excuse_counter_discrepancy(self):
        for batch in self.end:
            batch["a"]["cache"]["misses"] += 1
        self.assertEqual(self.pilot(False, False)["reasons"], ["counter reconciliation"])

    def test_execution_identity(self):
        original = self.rows[0]
        for change in (dict(scenario="unknown"), dict(scenario="t1_c0_quietA"),
                       dict(scenario="t0_c1_quietA"), dict(tenant=2), dict(iteration=-1),
                       dict(iteration=12), dict(iteration=1), dict(slot=10)):
            with self.subTest(change=change):
                self.rows[0] = dict(original, **change)
                self.assertIn("execution identity", self.evaluate()["reasons"])

    def test_non_boundary_early_or_excessively_late(self):
        for skew in (-1, 1001):
            row = self.rows[3]
            row["started"] = (EPOCH + row["slot"]) * 1000 + skew
            row["ended"] = row["started"] + 12
            self.assertEqual(self.evaluate()["reasons"], ["timing"])

    def test_suppression_cannot_replace_or_hide_arrivals(self):
        endpoint = dict(tenant=0, scenario="t0_c0_quietA", slot=120, iteration=12, reason="endpoint")
        self.assertTrue(self.evaluate([endpoint])["valid"])
        for bad in ([endpoint, endpoint], [dict(endpoint, reason="unexpected")],
                    [dict(endpoint, iteration=13, slot=130)], [dict(endpoint, iteration=11, slot=110)],
                    [dict(endpoint, tenant=1)], [dict(endpoint, slot=121)]):
            self.assertIn("unexpected suppression", self.evaluate(bad)["reasons"])
        self.assertIn("dropped iterations", self.evaluate([endpoint], (1, 0))["reasons"])
        self.rows.pop()
        self.rows.append(self.rows[0])
        result = self.evaluate([endpoint])
        self.assertIn("arrival distribution", result["reasons"])
        self.assertEqual((result["missingArrivals"], result["duplicateArrivals"]), (1, 1))

    def test_raw_execution_evidence_and_setup_exclusion(self):
        def point(metric, **tags):
            return e.encode(dict(type="Point", metric=metric, data=dict(value=1, tags=tags)))

        tags = dict(scenario="t0_c0_quietA", tenantIndex="0", iteration="0", slot="0",
                    started=str(EPOCH*1000), ended=str(EPOCH*1000+1), valid="true", code="200")
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "raw"
            path.write_text("\n".join([point("http_reqs", name="token", status="0")]*10 +
                                      [point("http_reqs", name="token", status="200")]*3 +
                                      [point("vc4_data_ms", **tags), point("vc4_suppressed",
                                       scenario="t0_c0_quietA", tenantIndex="0", iteration="12",
                                       slot="120", reason="endpoint")]))
            rows, drops, suppressed = a.read_raw(path)
            self.assertEqual(rows, [dict(self.rows[0], ms=1.0, ended=EPOCH*1000+1)])
            self.assertEqual(drops, [0, 0])
            self.assertEqual(suppressed, [dict(scenario="t0_c0_quietA", tenant=0,
                                               iteration=12, slot=120, reason="endpoint")])
            for bad in (point("dropped_iterations", scenario="t0_c42_burst"),
                        point("vc4_data_ms", **dict(tags, iteration="1.5")),
                        point("vc4_data_ms", **{k: v for k, v in tags.items() if k != "iteration"})):
                path.write_text(bad)
                with self.assertRaises((KeyError, ValueError)):
                    a.read_raw(path)


class RecoveryTests(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch("runtime.environment", return_value={"host": "synthetic"}))
        self.enterContext(patch("runtime.command", side_effect=AssertionError("unexpected external command")))
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name)
        self.contract = dict(commit="a"*40, images={}, dirty=True, protocol=a.PROTOCOL, workload=a.CFG,
                             cpus=6, memoryBytes=1, docker="test", compose="test", python="test",
                             cpu="synthetic", host="synthetic")
        self.root = run.initialize(self.base, "full", self.contract)
        self.doc = run.read_manifest(self.root)
        self.records = run.status(self.root, self.doc)

    def complete(self, record):
        self.assertTrue(run.execute(self.root, self.doc, record, self.contract, synthetic, lambda: EPOCH-120))
        return next((self.root / record["slot"]).glob("attempt-*"))

    def test_replay_preserves_suppression_and_data_identity(self):
        def with_endpoint(folder, *args):
            synthetic(folder, *args)
            tags = dict(scenario="t0_c0_quietA", tenantIndex="0", iteration="12", slot="120", reason="endpoint")
            with (folder / "samples/k6-raw.ndjson").open("a") as stream:
                stream.write(e.encode(dict(type="Point", metric="vc4_suppressed", data=dict(tags=tags, value=1))) + "\n")

        record = self.records[0]
        self.assertTrue(run.execute(self.root, self.doc, record, self.contract, with_endpoint, lambda: EPOCH-120))
        folder = next((self.root / record["slot"]).glob("attempt-*"))
        self.assertEqual(e.verify(folder)["suppressed"], [dict(scenario="t0_c0_quietA", tenant=0,
                                                               iteration=12, slot=120, reason="endpoint")])
        rows = (folder / "data-samples.ndjson").read_text().splitlines()
        self.assertEqual(len(rows), 2070)
        self.assertEqual(json.loads(rows[0]), samples()[0])

    def test_complete_and_export_no_private_logs(self):
        path = self.complete(self.records[2])
        self.assertTrue(e.verify(path)["valid"])
        records = run.status(self.root, self.doc)
        output = run.export(self.root, self.doc, records, self.base / "public")
        self.assertFalse(any("synthetic local only" in p.read_text() for p in output.iterdir()))
        self.assertFalse(e.load(output / "manifest.json")["complete"])

    def test_ownership_required_for_seal_and_replay(self):
        path = self.complete(self.records[0])
        (path / "ownership.json").unlink()  # disposable fixture
        self.assertEqual(run.status(self.root, self.doc)[0]["state"], "corrupt")

        def missing(folder, *args):
            synthetic(folder, *args)
            (folder / "ownership.json").unlink()

        with self.assertRaises(FileNotFoundError):
            run.execute(self.root, self.doc, self.records[1], self.contract, missing, lambda: EPOCH-120)
        self.assertEqual(run.status(self.root, self.doc)[1]["state"], "invalid")

    def test_ownership_identity_and_inspected_ids(self):
        path = self.complete(self.records[1])
        file = path / "ownership.json"
        original = e.load(file)
        for case in ("attempt", "project", "missing", "extra", "duplicate", "short", "swapped"):
            with self.subTest(case=case):
                record = deepcopy(original)
                ids = record["containers"]
                if case in ("attempt", "project"):
                    record[case] += "0"
                elif case == "missing":
                    ids.pop("app")
                elif case == "extra":
                    ids["other"] = "a"*64
                elif case == "duplicate":
                    ids["app"] = ids["redis"]
                elif case == "short":
                    ids["app"] = ids["app"][:12]
                else:
                    ids["app"], ids["redis"] = ids["redis"], ids["app"]
                file.write_text(e.encode(record))
                # Even a matching inventory cannot make an inconsistent record valid.
                receipt = e.load(path / "receipt.json")
                receipt["sha256"] = e.inventory(path)
                (path / "receipt.json").write_text(e.encode(receipt))
                with self.assertRaisesRegex(ValueError, "ownership"):
                    e.verify(path)

    def diagnostic_fixture(self, mode="cache-aside"):
        path = self.complete(next(record for record in self.records if record["mode"] == mode))
        folder = path / "counters"
        meta = e.load(path / "manifest.json")
        start, end = e.load(folder / "start.json")[1], e.load(folder / "end.json")[0]
        history = folder / "history.ndjson"
        rows = [json.loads(line) for line in history.read_text().splitlines()]

        def replay(items):
            history.write_text("".join(e.encode(item) + "\n" for item in items))
            return e.forecast_activity(folder, meta, start, end)

        return rows, meta["tenants"], replay

    def test_history_order_and_completeness(self):
        rows, ids, replay = self.diagnostic_fixture()
        i = next(i for i, row in enumerate(rows) if row["second"] == 657)
        for replacement in ([], [rows[i], rows[i]], [rows[i+1], rows[i]], [dict(second=657, forecasts=[])]):
            with self.assertRaisesRegex(ValueError, "interval|diagnostic slot"):
                replay(rows[:i] + replacement + rows[i+1:])
        with self.assertRaisesRegex(ValueError, "missing collection"):
            replay(rows[:-1])
        rows[i]["snapshots"].pop(ids[0])
        with self.assertRaisesRegex(ValueError, "diagnostic tenants"):
            replay(rows)

    def test_diagnostic_clock_and_serial_latency(self):
        rows, ids, replay = self.diagnostic_fixture()
        first = next(row["snapshots"] for row in rows if row["second"] == 657)
        for tenant, delay in zip(ids, (2.51, 3.11, 3.71)):
            first[tenant]["capturedAtUtc"] = iso(EPOCH+657+delay).replace("+00:00", "Z")
        self.assertTrue(replay(rows)[2])
        for offsets in ((-0.01, 0, 0), (2.61, 2.7, 2.8), (0, 0.1, 3.81), (0.2, 0.1, 0.3)):
            with self.subTest(offsets=offsets):
                for tenant, delay in zip(ids, offsets):
                    first[tenant]["capturedAtUtc"] = iso(EPOCH+657+delay)
                with self.assertRaisesRegex(ValueError, "diagnostic timing"):
                    replay(rows)

    def test_preburst_diagnostic_must_precede_burst(self):
        rows, ids, replay = self.diagnostic_fixture()
        before = next(row["snapshots"] for row in rows if row["second"] == 718)
        before[ids[-1]]["capturedAtUtc"] = iso(EPOCH+719.999)
        self.assertTrue(replay(rows)[2])
        before[ids[-1]]["capturedAtUtc"] = iso(EPOCH+720)
        with self.assertRaisesRegex(ValueError, "diagnostic timing"):
            replay(rows)

    def test_v3_forecast_timestamps_preserve_activation(self):
        self.assertEqual(e.forecast_stamp("1970-01-01T00:00:01.250Z"), 1250)
        rows, ids, replay = self.diagnostic_fixture(mode="predictive-warming")
        activity, _, observed = replay(rows)
        self.assertTrue(observed)
        self.assertEqual(activity, {tenant: dict(eligible=1, matched=1) for tenant in ids})

    def test_v3_forecast_rejects_invalid_timestamp_and_legacy_schema(self):
        rows, _, replay = self.diagnostic_fixture()
        forecast = next(row["forecasts"][0] for row in rows if row["forecasts"])
        canonical = forecast["generated_at"]
        for field, invalid in (
            ("generated_at", canonical + "Z"),
            ("generated_at", canonical[:-1]),
            ("generated_at", canonical[:-1] + "+00:00"),
            ("generated_at", "2026-02-30T12:00:00.000Z"),
            ("generated_at", "2026-01-01T12:00:00Z"),
            ("generated_at", 1767268800000),
            ("latest_observed_at", {"timestamp": canonical}),
            ("predicted_spike_at", None),
            ("schema_version", 2),
            ("schema_version", "3"),
        ):
            with self.subTest(field=field, invalid=invalid):
                original = forecast[field]
                forecast[field] = invalid
                with self.assertRaises(ValueError):
                    replay(rows)
                forecast[field] = original

    def test_v3_insufficient_history_has_no_activation(self):
        rows, ids, replay = self.diagnostic_fixture()
        for row in rows:
            for forecast in row["forecasts"]:
                forecast.update(method="none", confidence="low", reason="insufficient_history",
                                latest_observed_at=None, predicted_spike_at=None, current_baseline=None)
        activity, _, observed = replay(rows)
        self.assertTrue(observed)
        self.assertEqual(activity, {tenant: dict(eligible=0, matched=0) for tenant in ids})

    def test_build_input_drift_and_exclusions(self):
        source = self.base / "source"
        here = source / "benchmarks/phase4"
        here.mkdir(parents=True)
        inputs = ["src/test/java/Example.java", "src/test/resources/input.txt",
                  "src/main/java/Example.java", "src/main/resources/application.properties.example"]
        private = "src/main/resources/application.properties"
        for name in inputs + [private, "pom.xml", "Dockerfile", ".dockerignore", "forecaster/.dockerignore",
                              "forecaster/Dockerfile", "forecaster/requirements.txt",
                              "forecaster/slidingWindowForecaster.py", "forecaster/run_forecaster_loop.py",
                              "forecaster/v2/history-export.csv", "forecaster/v3/history-export.csv",
                              "target/output.jar", ".env", "benchmarks/phase4/analysis.py"]:
            file = source / name
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text("fixture")
        listing = "\0".join(inputs + [private, ""])
        with patch("runtime.ROOT", source), patch("runtime.HERE", here), patch("runtime.command", return_value=listing):
            hashes = runtime.source_hashes()
            self.assertEqual(list(hashes), sorted(hashes))
            self.assertTrue(set(hashes).isdisjoint({private, ".env", "target/output.jar",
                                                    "forecaster/v2/history-export.csv",
                                                    "forecaster/v3/history-export.csv"}))
            contract = dict(self.contract, sourceHashes=hashes)
            doc = dict(self.doc, contract=contract)
            for name in inputs + ["forecaster/.dockerignore"]:
                with self.subTest(name=name):
                    (source / name).write_text("changed")
                    changed = runtime.source_hashes()
                    self.assertEqual([k for k in hashes if hashes[k] != changed[k]], [name])
                    with self.assertRaisesRegex(ValueError, "drift"):
                        run.schedule_runs(self.root, doc, self.records, "resume", None, None,
                                          dict(contract, sourceHashes=changed), Mock())
                    (source / name).write_text("fixture")

    def test_corrupt_and_missing_evidence(self):
        for i, name in enumerate(("app.log", "counters/start.json")):
            path = self.complete(self.records[i])
            if i:
                (path / name).unlink()  # synthetic temporary fixture only
            else:
                (path / name).write_text("corrupt")
            self.assertEqual(run.status(self.root, self.doc)[i]["state"], "corrupt")

    def test_resume_after_seven_keeps_completed_attempts(self):
        receipts = [self.complete(r) / "receipt.json" for r in self.records[:7]]
        original = [e.digest(p) for p in receipts]
        with self.assertRaises(KeyboardInterrupt):
            run.execute(self.root, self.doc, self.records[7], self.contract, Mock(side_effect=KeyboardInterrupt),
                        lambda: EPOCH-120)
        records = run.status(self.root, self.doc)
        self.assertEqual(records[7]["state"], "interrupted")
        with self.assertRaisesRegex(ValueError, "explicit retry"):
            run.schedule_runs(self.root, self.doc, records, "resume", None, None, self.contract, Mock())
        retry = records[7]["attempts"][0]["id"]
        calls = Mock(side_effect=synthetic)
        with patch("run_experiment.time.time", return_value=EPOCH-120):
            run.schedule_runs(self.root, self.doc, records, "resume", None, retry, self.contract, calls)
        self.assertEqual(calls.call_count, 2)
        self.assertEqual([e.digest(p) for p in receipts], original)
        after = run.status(self.root, self.doc)
        self.assertTrue(all(r["state"] == "valid" for r in after))
        self.assertEqual(len(after[7]["attempts"]), 2)

    def test_incomplete_no_receipt(self):
        folder = self.root / self.records[0]["slot"] / ("attempt-0001-" + "a"*32)
        folder.mkdir(parents=True)
        self.assertEqual(run.status(self.root, self.doc)[0]["state"], "interrupted")

    def test_drift_refused_before_execution(self):
        for key in ("commit", "images", "protocol", "workload", "memoryBytes", "python"):
            runner = Mock()
            with self.assertRaisesRegex(ValueError, "drift"):
                run.schedule_runs(self.root, self.doc, self.records, "resume", None, None,
                                  dict(self.contract, **{key: "changed"}), runner)
            runner.assert_not_called()

    def test_drift_between_slots_aborts_plan(self):
        runner = Mock(side_effect=synthetic)
        refresh = Mock(side_effect=[self.contract, dict(self.contract, cpus=1)])
        with patch("run_experiment.time.time", return_value=EPOCH-120):
            with self.assertRaisesRegex(ValueError, "drift"):
                run.schedule_runs(self.root, self.doc, self.records, "run", None, None,
                                  self.contract, runner, refresh)
        self.assertEqual(runner.call_count, 1)

    def test_one_slot_and_failed_attempt_are_append_only(self):
        slot = self.records[1]["slot"]
        with patch("run_experiment.time.time", return_value=EPOCH-120):
            with self.assertRaises(TimeoutError):
                run.schedule_runs(self.root, self.doc, self.records, "one", slot, None,
                                  self.contract, Mock(side_effect=TimeoutError()))
            records = run.status(self.root, self.doc)
            self.assertEqual(records[1]["state"], "invalid")
            retry = records[1]["attempts"][0]["id"]
            run.schedule_runs(self.root, self.doc, records, "one", slot, retry, self.contract, synthetic)
        after = run.status(self.root, self.doc)
        self.assertEqual([r["state"] for r in after[1]["attempts"]], ["invalid", "valid"])
        self.assertEqual(sum(r["state"] == "pending" for r in after), 8)

    def test_raw_drop_phase_classification(self):
        path = self.base / "raw"
        path.write_text("\n".join(e.encode(dict(type="Point", metric="dropped_iterations",
            data=dict(value=1, tags=dict(scenario=f"t0_c{i}_burst")))) for i in (0, 2, 3)))
        self.assertEqual(a.read_raw(path), ([], [1, 2], []))

    def test_experiment_manifest_integrity(self):
        (self.root / "experiment.json").write_text(e.encode(dict(self.doc, kind="pilot")))
        with self.assertRaisesRegex(ValueError, "integrity"):
            run.read_manifest(self.root)

    def test_legacy_protocol_requires_original_harness(self):
        for protocol in (1, 2):
            with self.subTest(protocol=protocol):
                legacy = run.initialize(self.base, "pilot", dict(self.contract, protocol=protocol))
                with self.assertRaisesRegex(ValueError, "unsupported protocol"):
                    run.read_manifest(legacy)

    def test_attempt_crossing_utc_midnight_is_rejected_before_provisioning(self):
        runner = Mock()
        near_midnight = EPOCH + 12 * 3600 - 180
        with self.assertRaisesRegex(ValueError, "avoid UTC midnight"):
            run.execute(self.root, self.doc, self.records[0], self.contract, runner, lambda: near_midnight)
        runner.assert_not_called()
        self.assertFalse((self.root / self.records[0]["slot"]).exists())

    def resource_layout(self):
        project = "vc4-" + "0"*32
        labels = {"vc4.attempt": project}
        config = dict(name=project, volumes={k: dict(name=project+"_"+k, labels=labels)
                      for k in runtime.VOLUMES}, networks=dict(isolated=dict(
                      name=project+"_isolated", labels=labels, internal=True)), services={})
        images = {s: dict(ref=s+":test") for s in e.SERVICES}
        for s in e.SERVICES:
            config["services"][s] = dict(image=images[s]["ref"], labels=labels, networks={"isolated": {}},
                                         volumes=[])
        config["services"]["app"]["environment"] = {"VELOCACHE_FORECAST_DIRECTORY": "/app/forecaster/v3"}
        for s, key, target in (("app", "forecast", "/app/forecaster/v3"),
                               ("forecaster", "forecast", "/app/forecaster/v3"),
                               ("collector", "forecast", "/forecast"),
                               ("postgres", "pg", "/var/lib/postgresql/data"), ("redis", "rd", "/data")):
            config["services"][s]["volumes"].append(dict(type="volume", source=key, target=target,
                                                          read_only=s == "collector"))
        for s, files, folder in (("collector", ["analysis.py", "collector.py", "workload.json"], "counters"),
                                 ("k6", ["workload.js", "workload.json"], "samples")):
            mounts = config["services"][s]["volumes"]
            for name in files:
                mounts.append(dict(type="bind", source=str(runtime.HERE/name),
                                   target="/harness/"+name, read_only=True))
            mounts.append(dict(type="bind", source=str(self.root/folder), target="/evidence"))
        return config, project, images

    def test_mount_permissions(self):
        config, project, images = self.resource_layout()
        for name, service in config["services"].items():
            for mount in service["volumes"]:
                with self.subTest(service=name, target=mount["target"]):
                    original = mount.get("read_only", False)
                    mount["read_only"] = not original
                    with self.assertRaisesRegex(ValueError, "mount access"):
                        runtime.validate_config(config, project, self.root, images)
                    mount["read_only"] = original
        config["services"]["collector"]["volumes"][0].pop("read_only")
        with self.assertRaisesRegex(ValueError, "mount access"):
            runtime.validate_config(config, project, self.root, images)

    def test_resolved_resource_layout(self):
        config, project, images = self.resource_layout()
        runtime.validate_config(config, project, self.root, images)
        for key, value in (("ports", [8080]), ("container_name", "velocache-app"),
                           ("volumes_from", ["legacy"])):
            unsafe = deepcopy(config)
            unsafe["services"]["app"][key] = value
            with self.assertRaises(ValueError):
                runtime.validate_config(unsafe, project, self.root, images)
        for key in ("external", "driver_opts"):
            unsafe = deepcopy(config)
            unsafe["volumes"]["pg"][key] = True
            with self.assertRaises(ValueError):
                runtime.validate_config(unsafe, project, self.root, images)
        config["services"]["k6"]["volumes"][-1]["source"] = str(runtime.ROOT)
        with self.assertRaisesRegex(ValueError, "unexpected bind"):
            runtime.validate_config(config, project, self.root, images)

    def test_forecast_mounts_and_override_cannot_split_app_and_worker(self):
        config, project, images = self.resource_layout()
        for service in ("app", "forecaster"):
            with self.subTest(service=service):
                broken = deepcopy(config)
                broken["services"][service]["volumes"][0]["target"] = "/app/forecaster/v2"
                with self.assertRaisesRegex(ValueError, "mount target"):
                    runtime.validate_config(broken, project, self.root, images)
        for environment in ({}, {"VELOCACHE_FORECAST_DIRECTORY": "/app/forecaster/v2"}):
            broken = deepcopy(config)
            broken["services"]["app"]["environment"] = environment
            with self.assertRaisesRegex(ValueError, "forecast directory"):
                runtime.validate_config(broken, project, self.root, images)

    def test_lock_conflict_and_stale_file(self):
        with run.exclusive(self.root):
            with self.assertRaises(RuntimeError):
                with run.exclusive(self.root):
                    self.fail("second owner")
        self.assertTrue((self.root / "execution.lock").exists())
        with run.exclusive(self.root):
            self.assertEqual(run.read_manifest(self.root), self.doc)

    def test_redaction(self):
        text = "Authorization: Bearer test\nops-key: token\nPASSWORD=bad\nfoo.12345678901.1234567890\nmaskme"
        clean = e.safe_log(text, ["maskme"])
        for word in ("test", "token", "bad", "foo", "maskme"):
            self.assertNotIn(word, clean)

    @patch("runtime.docker")
    def test_existing_resource_blocks_creation(self, docker):
        docker.return_value = "vc4-example_pg"
        with self.assertRaisesRegex(ValueError, "collision"):
            runtime.untouched("vc4-example")
        docker.assert_called_once_with("volume", "ls", "--format", "{{.Name}}")

    @patch("runtime.docker")
    def test_unsafe_config_cannot_provision(self, docker):
        docker.return_value = '{"name":"velocache"}'
        meta = dict(project="vc4-" + "f"*32, mode=a.MODES[1], tenants=IDS, epochMs=EPOCH*1000)
        with self.assertRaisesRegex(ValueError, "unsafe project"):
            runtime.run(self.root, meta, {}, Mock())
        self.assertEqual(docker.call_count, 1)
        self.assertIn("config", docker.call_args.args)

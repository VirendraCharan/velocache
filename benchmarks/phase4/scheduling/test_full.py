"""Offline full-profile fixtures. No live engine, receiver or historical files."""
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import full_check as full
import run
from test_scheduling import EPOCH, iso, point

# First pilot endpoint dispatches, by cycle and originating segment.
PILOT = [("12", "012", "2"), ("12", "02", "01"), ("0", "02", "12"),
         ("2", "02", "012"), ("2", "012", "012")]


def fixture(overrun=False, early=False, endpoints="pilot"):
    ledger, raw = [], []
    for tenant in range(3):
        at = EPOCH-10000+tenant*100
        ledger.append(dict(seq=tenant+1, kind="token", tenant=tenant, status=200, received=at))
        raw.append(point("http_reqs", at+1, dict(method="POST", name="token", status="200")))
    for cycle in range(5):
        for s, (segment, offset, n, step) in enumerate((
                ("quietA", 0, 12, 10), ("burst", 120, 120, 1), ("quietB", 240, 6, 10))):
            for i in range(n+1):
                slot = cycle*300+offset+i*step
                for t in range(3):
                    if i == n and not (endpoints == "all" or endpoints == "pilot" and str(t) in PILOT[cycle][s]):
                        continue
                    name = f"t{t}_c{cycle}_{segment}"
                    tags = dict(scenario=name, tenantIndex=str(t), slot=str(slot), iteration=str(i))
                    target = EPOCH+slot*1000
                    if i == n and not overrun:
                        raw.append(point("vc4_suppressed", target-80, dict(tags, reason="endpoint")))
                        raw.append(point("iterations", target-79, dict(scenario=name)))
                        continue
                    skew = -{0: 7, 600: 55, 1500: 120}.get(slot, 6) if early else cycle+t
                    start = target+skew
                    ledger.append(dict(seq=len(ledger)+1, kind="data", tenant=t, status=200, received=start+10))
                    raw.append(point("http_reqs", start+206, dict(method="GET", scenario=name, name="data", status="200")))
                    raw.append(point("vc4_data_ms", start+207, dict(tags, started=str(start), ended=str(start+207),
                                                                  code="200", valid="true"), 206.5))
                    raw.append(point("iterations", start+208, dict(scenario=name)))
    return ledger, raw


def select(raw, metric="vc4_data_ms", n=0):
    return [p["data"] for p in raw if p["metric"] == metric][n]


class FullTests(unittest.TestCase):
    def test_exact_contract_and_boundary_report(self):
        for style, count in (("none", 0), ("pilot", 30), ("all", 45)):
            ledger, raw = fixture(endpoints=style)
            r = full.verify(EPOCH, ledger, reversed(raw))
            self.assertEqual((r["scenarios"], r["total"], len(r["suppressed"])), (45, 2070, count))
            self.assertEqual(r["training"]["perTenant"], [276]*3)
            self.assertEqual(r["measurement"]["perTenant"], [414]*3)
            self.assertEqual(r["burstEntry"]["count"], 90)
            self.assertEqual([c["count"] for c in r["cycles"]], [414]*5)
            self.assertEqual([(c["minMs"], c["maxMs"]) for c in r["cycles"]], [(i, i+2) for i in range(5)])
            self.assertEqual([r[k]["count"] for k in ("training", "measurement")], [828, 1242])
            self.assertEqual(len(r["boundaries"]), 90)
            self.assertEqual([x["slot"] for x in r["final"]], [1490]*3)
            self.assertEqual([x["skewMs"] for x in r["final"]], [4, 5, 6])
            self.assertEqual(len({x["receiverSeq"] for x in r["arrivals"]}), 2070)

    def test_pilot_overruns_and_early_starts(self):
        ledger, raw = fixture(overrun=True, early=True)
        tags = [p["data"]["tags"] for p in raw if p["metric"] == "vc4_data_ms"]
        identities = {(t["tenantIndex"], t["slot"]) for t in tags}
        measured = [int(t["slot"]) for t in tags if int(t["slot"]) >= 600]
        self.assertEqual((len(tags), len(tags)-len(identities), measured.count(1500)), (2100, 27, 3))
        self.assertEqual((len(tags)-len(measured), len(measured), sum(120 <= s%300 < 130 for s in measured)),
                         (838, 1262, 93))
        self.assertEqual(sum(int(t["started"]) < EPOCH+600000 and t["slot"] == "600" for t in tags), 5)
        with self.assertRaisesRegex(ValueError, "receiver count"):
            full.verify(EPOCH, ledger, raw)
        with self.assertRaisesRegex(ValueError, "receiver count"):
            full.verify(EPOCH, *fixture(overrun=True))
        with self.assertRaisesRegex(ValueError, "timing"):
            full.verify(EPOCH, *fixture(early=True))

    def test_start_skew_at_epoch_measurement_burst_and_end(self):
        for slot, skew in ((0, -7), (600, -55), (720, -120), (1490, 1001), (1490, 1000)):
            ledger, raw = fixture()
            i = next(i for i, tags in enumerate(p["data"]["tags"] for p in raw if p["metric"] == "vc4_data_ms")
                     if int(tags["slot"]) == slot)
            at = EPOCH+slot*1000+skew
            data = select(raw, n=i)
            data["tags"].update(started=str(at), ended=str(at+207))
            data["time"] = iso(at+207)
            select(raw, "http_reqs", i+3)["time"] = iso(at+206)
            ledger[i+3]["received"] = at+10
            if skew == 1000:
                self.assertTrue(full.verify(EPOCH, ledger, raw)["valid"])
            else:
                with self.assertRaisesRegex(ValueError, "timing"):
                    full.verify(EPOCH, ledger, raw)

    def test_identity_endpoint_and_response_rejections(self):
        for metric, change in (("vc4_data_ms", dict(iteration="12", slot="120")),
                               ("vc4_data_ms", dict(scenario="t1_c0_quietA")),
                               ("vc4_data_ms", dict(valid="false")), ("vc4_data_ms", dict(code="429")),
                               ("vc4_suppressed", dict(iteration="13")), ("vc4_suppressed", dict(slot="110")),
                               ("vc4_suppressed", dict(reason="unexpected"))):
            ledger, raw = fixture()
            select(raw, metric)["tags"].update(change)
            with self.assertRaises(ValueError):
                full.verify(EPOCH, ledger, raw)
        ledger, raw = fixture()
        select(raw, n=-1)["tags"].update(iteration="6", slot="1500")
        with self.assertRaisesRegex(ValueError, "unexpected"):
            full.verify(EPOCH, ledger, raw)

    def test_missing_extra_duplicates_and_drops(self):
        for metric in ("vc4_data_ms", "http_reqs", "iterations", "vc4_suppressed"):
            for extra in (False, True):
                ledger, raw = fixture()
                row = next(p for p in raw[3:] if p["metric"] == metric)
                if extra:
                    raw.append(row)
                else:
                    raw.remove(row)
                with self.assertRaises(ValueError):
                    full.verify(EPOCH, ledger, raw)
        ledger, raw = fixture()
        raw.append(point("dropped_iterations", EPOCH, dict(scenario="t0_c0_quietA")))
        with self.assertRaisesRegex(ValueError, "dropped"):
            full.verify(EPOCH, ledger, raw)

    def test_three_way_and_setup(self):
        for error in ("receiver", "http", "inverted", "status", "setup", "setup order", "setup duplicate"):
            ledger, raw = fixture()
            if error == "receiver":
                ledger[6]["received"] = EPOCH+12
            elif error == "http":
                select(raw, "http_reqs", 6)["time"] = iso(EPOCH+12)
            elif error == "inverted":
                ledger[3]["received"] = EPOCH+207
            elif error == "status":
                select(raw, "http_reqs", 3)["tags"]["status"] = "500"
            elif error == "setup":
                raw[0]["data"]["tags"]["status"] = "0"
            elif error == "setup order":
                raw[0]["data"]["time"] = iso(EPOCH-8000)
            else:
                raw.append(raw[0])
            with self.subTest(error=error), self.assertRaises(ValueError):
                full.verify(EPOCH, ledger, raw)


class RunnerTests(unittest.TestCase):
    def setUp(self):
        self.base = Path(self.enterContext(tempfile.TemporaryDirectory())).resolve()
        self.enterContext(patch.object(run, "BASE", self.base))
        self.enterContext(patch("builtins.print"))
        self.docker = self.enterContext(patch.object(run, "docker", side_effect=self.mock_docker))
        self.enterContext(patch.object(run, "inspect", side_effect=self.inspect))
        self.enterContext(patch("run.time.time", return_value=EPOCH/1000-100))
        self.enterContext(patch("run.time.time_ns", side_effect=[(EPOCH-90000)*10**6, (EPOCH+1500010)*10**6]))
        self.ids = {"app": "a"*64, "k6": "b"*64}
        self.status = dict.fromkeys(self.ids, "created")
        self.stops = []
        self.partial = self.fail_stop = self.fail_inspect = False

    def inspect(self, project, name, cid):
        self.assertEqual(cid, self.ids[name])
        if self.fail_inspect and name == "k6" and self.status[name] == "running":
            raise ValueError("inspection failure")
        return dict(id=cid, image=full.IMAGES[name][1], status=self.status[name],
                    exit=0, oom=False, restarts=0, health="healthy" if self.status[name] == "running" else "unhealthy")

    def mock_docker(self, *args, **kwargs):
        op = args[0]
        if op == "compose":
            if "create" in args:
                if self.partial:
                    raise subprocess.TimeoutExpired("create", 35)
                return ""
            env = kwargs["env"]
            self.assertEqual(env["SCHED_PROFILE"], "workload.json")
            self.project = env["SCHED_PROJECT"]
            self.folder = Path(env["SCHED_ROOT"])
            services = {}
            for name, files in (("app", ["receiver.py"]), ("k6", ["workload.js", "workload.json"])):
                mounts = [dict(type="bind", source=str(self.folder/"inputs"/f), target="/inputs/"+f,
                               read_only=True) for f in files]
                mounts.append(dict(type="bind", source=str(self.folder/("samples" if name == "k6" else "receiver")),
                                   target="/out"))
                services[name] = dict(image=full.IMAGES[name][0], networks={"isolated": None},
                                      pull_policy="never", volumes=mounts)
            return json.dumps(dict(name=self.project, services=services,
                                   networks=dict(isolated=dict(internal=True, name=self.project+"_isolated"))))
        if op == "image":
            return next(i for r, i in full.IMAGES.values() if r == args[-1])
        if op == "network" and args[1] == "inspect":
            return json.dumps([dict(Internal=True, Id="c"*64, Labels={"vc4.schedule": self.project,
                                "com.docker.compose.project": self.project})])
        if op == "ps" and "--no-trunc" in args:
            name = args[-1].split("=")[-1]
            return "" if self.partial and name == "k6" else self.ids[name]
        if op in ("ps", "network"):
            return ""
        if op in ("start", "stop"):
            name = next(n for n, cid in self.ids.items() if cid == args[-1])
            if op == "stop":
                self.stops.append(name)
                if self.fail_stop and name == "k6":
                    raise ValueError("stop failure")
            self.status[name] = "running" if op == "start" else "exited"
            if name == "app" and op == "start":
                (self.folder/"receiver/ledger.ndjson").touch()
            return ""
        if op == "wait":
            self.assertEqual(kwargs["timeout"], 1680)
            if self.fail_stop or self.fail_inspect:
                raise subprocess.TimeoutExpired("wait", 1680)
            self.status["k6"] = "exited"
            for path, rows in zip(("receiver/ledger.ndjson", "samples/raw.ndjson"), fixture()):
                (self.folder/path).write_text("\n".join(map(json.dumps, rows)), encoding="utf8")
            run.time.time.return_value = EPOCH/1000+1500
            return "0"
        self.fail("unplanned Docker operation")

    def test_full_seal_replay_health_and_integrity(self):
        self.assertEqual(run.run(full=True), 0)
        self.assertEqual(full.replay(self.folder)["total"], 2070)
        self.assertEqual(full.load(self.folder/"runtime.json")["app"]["health"], "unhealthy")
        path = self.folder/"pre-stop.json"
        before = full.load(path)
        before["receiver"]["health"] = "unhealthy"
        path.write_text(json.dumps(before))
        with self.assertRaisesRegex(ValueError, "readiness"):
            full.check(self.folder)
        with self.assertRaisesRegex(ValueError, "altered"):
            full.replay(self.folder)

    def test_partial_create_preserves_owned_ids(self):
        self.partial = True
        self.assertEqual(run.run(full=True), 1)
        report = full.load(self.folder/"provision.json")
        self.assertEqual(report["containers"]["app"]["id"], self.ids["app"])
        self.assertIn("k6", report["errors"])
        self.assertFalse(full.load(self.folder/"receipt.json")["valid"])
        self.assertFalse(self.stops)

    def test_runtime_failures_and_provisioning_drift(self):
        self.assertEqual(run.run(full=True), 0)
        path = self.folder/"runtime.json"
        original = full.load(path)
        for name in ("k6", "app"):
            for field, value in (("oom", True), ("restarts", 1), ("exit", 1)):
                path.write_text(json.dumps({**original, name: {**original[name], field: value}}))
                with self.assertRaisesRegex(ValueError, "runtime provenance"):
                    full.check(self.folder)
        path.write_text(json.dumps(original))
        provision = full.load(self.folder/"provision.json")
        provision["network"] = "d"*64
        (self.folder/"provision.json").write_text(json.dumps(provision))
        with self.assertRaisesRegex(ValueError, "provisioning identity"):
            full.check(self.folder)

    def test_profile_drift_stops_before_provisioning(self):
        with patch.dict(full.PINNED, {"workload.json": "0"*64}):
            self.assertEqual(run.run(full=True), 1)
        self.docker.assert_not_called()

    def test_first_stop_failure_still_attempts_second(self):
        self.fail_stop = True
        self.assertEqual(run.run(full=True), 1)
        self.assertEqual(self.stops, ["k6", "app"])
        self.assertIn("error", full.load(self.folder/"runtime.json")["k6"])
        self.assertEqual(full.load(self.folder/"failure.json")["reason"], "TimeoutExpired")

    def test_inspection_failure_never_stops_unverified_id(self):
        self.fail_inspect = True
        self.assertEqual(run.run(full=True), 1)
        self.assertEqual(self.stops, ["app"])
        self.assertEqual(full.load(self.folder/"runtime.json")["app"]["status"], "exited")

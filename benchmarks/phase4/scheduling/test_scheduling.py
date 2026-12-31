"""Offline fixtures only. Never call a Docker daemon or open a socket."""
from datetime import datetime, timezone
from io import BytesIO
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, patch

import check
import receiver
import run

HERE = Path(__file__).resolve().parent
EPOCH = 1767268800000


def iso(ms):
    return datetime.fromtimestamp(ms/1000, timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def point(metric, ms, tags, value=1):
    return dict(type="Point", metric=metric, data=dict(time=iso(ms), tags=tags, value=value))


def fixture(endpoints=True):
    ledger, raw = [], []
    for t in range(3):
        at = EPOCH-10000+t*100
        ledger.append(dict(seq=t+1, kind="token", tenant=t, status=200, received=at))
        raw.append(point("http_reqs", at+1, dict(method="POST", name="token", status="200")))
    for c in range(2):
        for part, offset, count in (("quietA", 0, 1), ("burst", 10, 10), ("quietB", 20, 1)):
            for i in range(count + int(endpoints)):
                for t in range(3):
                    name = f"t{t}_c{c}_{part}"
                    slot = 30*c + offset + (10 if i == count else i)
                    start = EPOCH+slot*1000
                    tags = dict(scenario=name, tenantIndex=str(t), slot=str(slot), iteration=str(i))
                    if i == count:
                        raw.append(point("vc4_suppressed", start-80, dict(tags, reason="endpoint")))
                    else:
                        ledger.append(dict(seq=len(ledger)+1, kind="data", tenant=t, status=200, received=start+3))
                        raw.append(point("http_reqs", start+6, dict(method="GET", scenario=name, name="data", status="200")))
                        raw.append(point("vc4_data_ms", start+7, dict(tags, started=str(start), ended=str(start+7),
                                                                     code="200", valid="true"), 6.5))
                    raw.append(point("iterations", start+8, dict(scenario=name)))
    return ledger, raw


class CheckerTests(unittest.TestCase):
    def setUp(self):
        self.ledger, self.raw = fixture()

    def verify(self):
        return check.verify(EPOCH, self.ledger, self.raw)

    def select(self, metric, n=0):
        return [p for p in self.raw if p["metric"] == metric][n]

    def test_exact_schedule_with_and_without_endpoints(self):
        for endpoints in (True, False):
            self.ledger, self.raw = fixture(endpoints)
            self.raw.reverse()
            result = self.verify()
            self.assertEqual([result[k] for k in ("training", "measurement", "total")], [36, 36, 72])
            self.assertEqual(result["perTenant"], [24]*3)
            self.assertEqual(len(result["suppressed"]), 18 if endpoints else 0)
            self.assertEqual(len({a["receiverSeq"] for a in result["arrivals"]}), 72)

    def test_missing_and_duplicate_in_each_stream(self):
        for metric in ("vc4_data_ms", "http_reqs", "iterations", "vc4_suppressed"):
            for duplicate in (True, False):
                with self.subTest(metric=metric, duplicate=duplicate):
                    self.ledger, self.raw = fixture()
                    row = self.select(metric, 3)
                    if duplicate:
                        self.raw.append(row)
                    else:
                        self.raw.remove(row)
                    with self.assertRaises(ValueError):
                        self.verify()
        for delta in (-1, 1):
            self.ledger, self.raw = fixture()
            self.ledger = self.ledger[:-1] if delta < 0 else self.ledger + [self.ledger[-1]]
            with self.assertRaises(ValueError):
                self.verify()

    def test_bad_identities_and_responses(self):
        for key, value in (("tenantIndex", "1"), ("iteration", "1"), ("slot", "60"),
                           ("scenario", "t0_c0_unexpected"), ("code", "429"), ("valid", "false"),
                           ("iteration", "0.0"), ("started", "invalid")):
            with self.subTest(key=key):
                self.ledger, self.raw = fixture()
                self.select("vc4_data_ms")["data"]["tags"][key] = value
                with self.assertRaises(ValueError):
                    self.verify()

    def test_http_status_method_name_scenario_value_and_time(self):
        for key, value in (("method", "POST"), ("name", "token"), ("scenario", "t0_c1_burst"),
                           ("status", "0"), ("value", 2), ("time", iso(EPOCH+999))):
            self.ledger, self.raw = fixture()
            data = self.select("http_reqs", 3)["data"]
            (data if key in data else data["tags"])[key] = value
            with self.assertRaises(ValueError):
                self.verify()

    def test_receiver_identity_status_sequence_and_time(self):
        for key, value in (("seq", 8), ("tenant", 1), ("kind", "unexpected"),
                           ("status", 403), ("received", EPOCH-1), ("received", EPOCH+7)):
            self.ledger, self.raw = fixture()
            self.ledger[3][key] = value
            with self.assertRaises(ValueError):
                self.verify()

    def test_ambiguous_receiver_or_http_completion(self):
        for stream in ("receiver", "http"):
            self.ledger, self.raw = fixture()
            if stream == "receiver":
                self.ledger[6]["received"] = EPOCH+4
            else:
                self.select("http_reqs", 9)["data"]["time"] = iso(EPOCH+10004)
            with self.assertRaisesRegex(ValueError, "ambiguous"):
                self.verify()

    def test_skew_limits_and_measurement_crossing(self):
        for index, offset, skew in ((0, 0, 1000), (0, 0, 1001), (36, 30, -1), (3, 10, -1)):
            self.ledger, self.raw = fixture()
            start = EPOCH + offset*1000 + skew
            data = self.select("vc4_data_ms", index)["data"]
            data["tags"].update(started=str(start), ended=str(start+7))
            data["time"] = iso(start+7)
            self.select("http_reqs", 3+index)["data"]["time"] = iso(start+6)
            self.ledger[3+index]["received"] = start+3
            if skew == 1000:
                self.assertTrue(self.verify()["valid"])
            else:
                with self.assertRaisesRegex(ValueError, "timing"):
                    self.verify()

    def test_suppression_cannot_cover_a_get(self):
        self.raw.remove(self.select("vc4_data_ms"))
        self.raw.remove(self.select("http_reqs", 3))
        self.ledger.pop(3)
        with self.assertRaises(ValueError):
            self.verify()

    def test_out_of_range_and_malformed_suppressions(self):
        for key, value in (("reason", "unexpected"), ("iteration", "2"), ("iteration", "0"),
                           ("tenantIndex", "1"), ("slot", "11")):
            self.ledger, self.raw = fixture()
            self.select("vc4_suppressed")["data"]["tags"][key] = value
            with self.assertRaisesRegex(ValueError, "suppression|tenant"):
                self.verify()

    def test_drop_and_extra_traffic(self):
        for metric in ("dropped_iterations", "vc4_unknown", "http_reqs"):
            self.ledger, self.raw = fixture()
            self.raw.append(point(metric, EPOCH, dict(name="other", scenario="t0_c0_quietA")))
            with self.assertRaises(ValueError):
                self.verify()

    def test_token_failure_and_extra_setup(self):
        self.raw[0]["data"]["tags"]["status"] = "0"
        with self.assertRaisesRegex(ValueError, "setup"):
            self.verify()
        self.ledger, self.raw = fixture()
        self.raw.append(self.raw[0])
        with self.assertRaisesRegex(ValueError, "setup"):
            self.verify()


class ToolingTests(unittest.TestCase):
    def test_receiver_wire_format_without_network(self):
        server = Mock(tenants=["a", "b", "c"], tokens=[receiver.token() for _ in range(3)], dev="fixture")

        def request(line, header):
            connection = Mock()
            connection.makefile.return_value = BytesIO((line + " HTTP/1.1\r\n" + header + "\r\n\r\n").encode())
            receiver.Handler(connection, ("127.0.0.1", 0), server)
            wire = b"".join(call.args[0] for call in connection.sendall.call_args_list)
            head, body = wire.split(b"\r\n\r\n")
            self.assertIn(f"Content-Length: {len(body)}".encode(), head)
            return body.decode()

        body = request("POST /api/dev/token?tenantId=b", "X-Dev-Secret: fixture")
        self.assertTrue(body == server.tokens[1])
        data = request("GET /api/data?endpoint=/api/data", "Authorization: Bearer " + body)
        self.assertEqual(data, "origin-data-for-b/api/data")
        self.assertEqual(request("PUT /wrong", "Host: app"), "rejected")
        self.assertEqual([c.args[:3] for c in server.record.call_args_list],
                         [("token", 1, 200), ("data", 1, 200), ("unexpected", -1, 403)])

    def test_production_setup_accepts_receiver_contract(self):
        tenants = ["test-0", "test-1", "test-2"]
        tokens = [receiver.token() for _ in tenants]
        dev = "fixture"
        responses = []
        for i, tenant in enumerate(tenants):
            kind, index, status, body = receiver.respond("POST", "/api/dev/token?tenantId="+tenant,
                                                        {"X-Dev-Secret": dev}, tenants, tokens, dev)
            self.assertEqual((kind, index, status), ("token", i, 200))
            self.assertTrue(body == tokens[i] and len(body.split(".")) == 3)
            responses.append(dict(status=status, body=body))
            self.assertEqual(receiver.respond("GET", "/api/data?endpoint=/api/data",
                             {"Authorization": "Bearer "+body}, tenants, tokens, dev),
                             ("data", i, 200, "origin-data-for-"+tenant+"/api/data"))
        for method, url in (("POST", "/api/dev/token?tenantId=test-0"), ("GET", "/api/data?endpoint=/api/data")):
            self.assertEqual(receiver.respond(method, url, {}, tenants, tokens, dev)[2], 403)
        cfg = check.load(HERE/"short.json")
        check.profile(cfg)
        subprocess.run(["node", "--experimental-vm-modules", str(HERE/"setup.mjs")], text=True,
                       input=json.dumps(dict(tenants=tenants, responses=responses, dev=dev, profile=cfg)),
                       check=True, timeout=10)

    def test_profile_is_independent(self):
        cfg = check.load(HERE/"short.json")
        cfg["segments"][0]["seconds"] = 11
        with self.assertRaises(ValueError):
            check.profile(cfg)

    def test_preflight_failure_preserves_fresh_directories(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(run, "BASE", Path(directory).resolve()), \
                patch.object(run, "docker", return_value=""), patch("builtins.print"):
            for _ in range(2):
                self.assertEqual(run.run(), 1)
            folders = list(Path(directory).iterdir())
            self.assertEqual(len(folders), 2)
            for folder in folders:
                self.assertFalse(check.load(folder/"receipt.json")["valid"])
                self.assertEqual(check.load(folder/"failure.json")["stage"], "prepare")
                self.assertEqual(check.digest(folder/"inputs/workload.js"), check.digest(HERE.parent/"workload.js"))

    def test_seal_replay_and_tamper(self):
        def prepare(folder, project):
            inputs = folder/"inputs"
            inputs.mkdir()
            for f in check.FILES:
                shutil.copyfile((HERE.parent if f == "workload.js" else HERE)/f, inputs/f)
            manifest = dict(project=project, protocol=2, epochMs=EPOCH, containers={"app": "a"*64, "k6": "b"*64},
                            images={s: dict(ref=r, id=i) for s, (r, i) in check.IMAGES.items()},
                            hashes={f: check.digest(inputs/f) for f in check.FILES})
            run.write(folder/"manifest.json", manifest)
            return manifest

        def execute(folder, manifest):
            run.write(folder/"ready.json", dict(atMs=EPOCH-30000, receiver=dict(
                id="a"*64, status="running", health="healthy")))
            run.write(folder/"runtime.json", {s: dict(image=i, id=manifest["containers"][s],
                      status="exited", exit=0, restarts=0, oom=False) for s, (_, i) in check.IMAGES.items()})
            for path, records in zip(("receiver/ledger.ndjson", "samples/raw.ndjson"), fixture()):
                (folder/path).parent.mkdir()
                (folder/path).write_text("\n".join(map(json.dumps, records)), encoding="utf8")

        with tempfile.TemporaryDirectory() as directory, patch.object(run, "BASE", Path(directory).resolve()), \
                patch.object(run, "prepare", prepare), patch.object(run, "execute", execute), \
                patch.object(run, "docker", side_effect=AssertionError), patch("builtins.print"):
            self.assertEqual(run.run(), 0)
            folder, = Path(directory).iterdir()
            check.replay(folder)
            with (folder/"samples/raw.ndjson").open("a") as stream:
                stream.write("\n")
            with self.assertRaisesRegex(ValueError, "altered"):
                check.replay(folder)

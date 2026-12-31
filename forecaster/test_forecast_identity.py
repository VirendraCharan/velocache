import csv
import json
import tempfile
import unittest
from datetime import datetime
from pathlib import Path
from unittest.mock import patch

import slidingWindowForecaster as worker


class ForecastIdentityTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.directory = self.root / "v3"
        self.directory.mkdir()
        override = patch.object(worker, "SCRIPT_DIR", folder.name)
        override.start()
        self.addCleanup(override.stop)
        clock = self.enterContext(patch.object(worker, "datetime", wraps=datetime))
        clock.now.return_value = datetime.fromisoformat("2027-01-01T00:05:00Z")

    def export(self, tenant, endpoint, counts=(1,)):
        name = worker.identity_digest(tenant, endpoint)
        path = self.directory / (name + "-export.csv")
        with path.open("w", encoding="utf-8", newline="") as stream:
            writer = csv.writer(stream)
            writer.writerow(["v3", tenant, endpoint])
            writer.writerow(["epoch_minute", "request_count"])
            writer.writerows(enumerate(counts, start=29979360))
        return self.directory / (name + "-forecast.json")

    def test_shared_vectors(self):
        self.assertEqual(worker.identity_digest("A", "/api/data"), "82eab67f94ee7ad7c158ca7e7162b932e8e6f8ef6c37148f3d8883a0bd26521a")
        self.assertEqual(worker.identity_digest("é:__", "/~雪"), "5d46dfb65b3577ed117af3151a734eed60247ba44b0209e1f8edcad8952886f2")

    def test_identity_and_insufficient_history(self):
        pairs = [(t, e) for t in ("A", "a", '../雪,":__\n', "長"*255)
                 for e in ("/A", "/a", "~a", "../a:__")]
        files = [self.export(*pair) for pair in pairs]
        self.assertEqual(len(set(files)), len(pairs))
        worker.run_all_exports()
        for path, pair in zip(files, pairs):
            data = json.loads(path.read_text())
            self.assertEqual((data["tenant_id"], data["endpoint"]), pair)
            self.assertEqual(data["reason"], "insufficient_history")

    def test_bad_exports_and_legacy_ignored(self):
        legacy = self.root / "old__~a-export.csv"
        legacy.write_text("legacy")
        v2 = self.root / "v2"
        v2.mkdir()
        legacy_content = "v2,A,/a\nminute,request_count\n0,1"
        legacy_export = v2 / (worker.identity_digest("A", "/a") + "-export.csv")
        legacy_export.write_text(legacy_content)
        for stem, content in [("0"*64, "bad"), ("1"*64, "v3,A,/a\nepoch_minute,request_count\n29979360,1"),
                              ("F"*64, "bad")]:
            (self.directory / (stem + "-export.csv")).write_text(content)
        valid = self.export("A", "/a")
        worker.run_all_exports()
        self.assertEqual(list(self.root.rglob("*-forecast.json")), [valid])
        self.assertEqual(legacy.read_text(), "legacy")
        self.assertEqual(legacy_export.read_text(), legacy_content)

    def test_rhythm_trend_and_failed_replacement(self):
        rhythm = self.export("A", "/a", [10, 1, 10, 1, 1])
        trend = self.export("B", "/a", [1, 2, 3, 4, 5])
        worker.run_all_exports()
        original = rhythm.read_bytes()
        self.assertEqual(json.loads(original)["confidence"], "high")
        self.assertEqual(json.loads(trend.read_bytes())["method"], "trend")
        with patch.object(worker.os, "replace", side_effect=OSError):
            worker.run_all_exports()
        self.assertEqual(original, rhythm.read_bytes())
        self.assertFalse(list(self.directory.glob("*.tmp")))

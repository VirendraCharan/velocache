import csv
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import slidingWindowForecaster as worker


class ForecastIdentityTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.directory = self.root / "v2"
        self.directory.mkdir()
        override = patch.object(worker, "SCRIPT_DIR", folder.name)
        override.start()
        self.addCleanup(override.stop)

    def export(self, tenant, endpoint, counts=(1,)):
        name = worker.identity_digest(tenant, endpoint)
        path = self.directory / (name + "-export.csv")
        with path.open("w", encoding="utf-8", newline="") as stream:
            writer = csv.writer(stream)
            writer.writerow(["v2", tenant, endpoint])
            writer.writerow(["minute", "request_count"])
            writer.writerows(enumerate(counts))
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
        for stem, content in [("0"*64, "bad"), ("1"*64, "v2,A,/a\nminute,request_count\n0,1"),
                              ("F"*64, "bad")]:
            (self.directory / (stem + "-export.csv")).write_text(content)
        valid = self.export("A", "/a")
        worker.run_all_exports()
        self.assertEqual(list(self.root.rglob("*-forecast.json")), [valid])
        self.assertEqual(legacy.read_text(), "legacy")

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

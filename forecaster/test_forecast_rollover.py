import csv
import json
import tempfile
import unittest
from datetime import datetime
from pathlib import Path
from unittest.mock import patch

import pandas as pd

import slidingWindowForecaster as worker


RHYTHM_COUNTS = (1, 10, 1, 10, 1)
SAME_DAY_MINUTES = range(29978698, 29978703)
MIDNIGHT_MINUTES = range(29979358, 29979363)
PRE_MIDNIGHT_MINUTES = range(29979355, 29979360)


class ForecastRolloverTests(unittest.TestCase):
    def setUp(self):
        directory = self.enterContext(tempfile.TemporaryDirectory())
        stem = worker.identity_digest("synthetic", "/api/data")
        self.export_path = Path(directory) / (stem + "-export.csv")
        self.forecast_path = Path(directory) / (stem + "-forecast.json")

    def write_export(self, minutes, counts=RHYTHM_COUNTS):
        with self.export_path.open("w", encoding="utf-8", newline="") as stream:
            writer = csv.writer(stream)
            writer.writerow(["v3", "synthetic", "/api/data"])
            writer.writerow(["epoch_minute", "request_count"])
            writer.writerows(zip(minutes, counts, strict=True))

    def forecast_at(self, utc_time):
        worker.run_forecast(self.export_path, now=datetime.fromisoformat(utc_time))
        return json.loads(self.forecast_path.read_text(encoding="utf-8"))

    def assert_rhythm_at(self, generated_at, expected_spike):
        result = self.forecast_at(generated_at)
        self.assertEqual(
            (result["predicted_spike_at"], result["method"], result["confidence"]),
            (expected_spike, "rhythm", "high"),
        )

    def test_same_day_rhythm(self):
        self.write_export(SAME_DAY_MINUTES)
        self.assert_rhythm_at("2026-12-31T13:02:00Z", "2026-12-31T13:03:00.000Z")

    def test_ordinary_midnight_rhythm(self):
        self.write_export(range(29977918, 29977923))
        self.assert_rhythm_at("2026-12-31T00:02:00Z", "2026-12-31T00:03:00.000Z")

    def test_month_end_rhythm(self):
        self.write_export(range(29934718, 29934723))
        self.assert_rhythm_at("2026-12-01T00:02:00Z", "2026-12-01T00:03:00.000Z")

    def test_year_end_rhythm(self):
        self.write_export(MIDNIGHT_MINUTES)
        self.assert_rhythm_at("2027-01-01T00:02:00Z", "2027-01-01T00:03:00.000Z")

    def test_trend_is_translation_invariant_across_midnight(self):
        counts = [1, 2, 3, 4, 5]
        same_day = pd.DataFrame({"epoch_minute": SAME_DAY_MINUTES, "request_count": counts})
        midnight = pd.DataFrame({"epoch_minute": MIDNIGHT_MINUTES, "request_count": counts})

        # With counts increasing by one per elapsed minute, the next five
        # predictions are 6 through 10 regardless of the starting instant.
        expected = [6, 7, 8, 9, 10]
        for label, history in (("same day", same_day), ("midnight", midnight)):
            with self.subTest(history=label):
                _, predictions = worker.forecast_next(history)
                self.assertEqual(len(predictions), len(expected))
                self.assertTrue(
                    all(abs(actual - target) <= 1e-9
                        for actual, target in zip(predictions, expected, strict=True)),
                    f"expected {expected}, got {predictions.tolist()}",
                )

    def test_prediction_horizon_crosses_midnight(self):
        self.write_export(PRE_MIDNIGHT_MINUTES)
        self.assert_rhythm_at("2026-12-31T23:59:00Z", "2027-01-01T00:00:00.000Z")

    def test_delayed_regeneration_preserves_target_date(self):
        # Rush starts at 23:55 and 23:58 imply a three-minute interval and
        # a 00:01 target. The export stays identical across both worker runs.
        self.write_export(PRE_MIDNIGHT_MINUTES, (10, 1, 1, 10, 1))
        self.assert_rhythm_at("2026-12-31T23:59:00Z", "2027-01-01T00:01:00.000Z")
        self.assert_rhythm_at("2027-01-01T00:00:00Z", "2027-01-01T00:01:00.000Z")

    def test_serializes_complete_v3_forecast_in_utc(self):
        self.write_export(MIDNIGHT_MINUTES)
        expected = {
            "schema_version": 3,
            "tenant_id": "synthetic",
            "endpoint": "/api/data",
            "latest_observed_at": "2027-01-01T00:02:00.000Z",
            "generated_at": "2027-01-01T00:02:27.418Z",
            "predicted_spike_at": "2027-01-01T00:03:00.000Z",
            "confidence": "high",
            "method": "rhythm",
            "current_baseline": 4.6,
            "reason": None,
        }
        for generation in ("2027-01-01T00:02:27.418923Z", "2027-01-01T05:32:27.418923+05:30"):
            with self.subTest(generation=generation):
                self.assertEqual(self.forecast_at(generation), expected)

    def test_observation_age_cutoff_uses_bucket_start(self):
        self.write_export(MIDNIGHT_MINUTES)
        for now in ("2027-01-01T00:16:59.999Z", "2027-01-01T00:17:00.000Z"):
            with self.subTest(now=now):
                self.assert_rhythm_at(now, "2027-01-01T00:03:00.000Z")
        for now in ("2027-01-01T00:17:00.001Z", "2027-01-02T00:02:00Z"):
            with self.subTest(now=now):
                result = self.forecast_at(now)
                self.assertEqual(result["reason"], "stale_observations")
                self.assertEqual(result["confidence"], "none")
                self.assertIsNone(result["predicted_spike_at"])

    def test_future_observation_is_non_actionable(self):
        self.write_export(MIDNIGHT_MINUTES)
        result = self.forecast_at("2027-01-01T00:01:59.999Z")
        self.assertEqual(result["reason"], "future_observations")
        self.assertEqual(result["confidence"], "none")
        self.assertIsNone(result["predicted_spike_at"])

    def test_empty_and_insufficient_history(self):
        for minutes, counts, latest in (
            ((), (), None),
            (range(29979358, 29979362), (1, 10, 1, 10), "2027-01-01T00:01:00.000Z"),
        ):
            with self.subTest(latest=latest):
                self.write_export(minutes, counts)
                result = self.forecast_at("2027-01-01T00:02:00Z")
                self.assertEqual(result["latest_observed_at"], latest)
                self.assertEqual(result["reason"], "insufficient_history")
                self.assertEqual(result["confidence"], "low")
                self.assertIsNone(result["predicted_spike_at"])

    def test_constant_traffic_has_no_spike(self):
        self.write_export(MIDNIGHT_MINUTES, (4, 4, 4, 4, 4))
        result = self.forecast_at("2027-01-01T00:02:00Z")
        self.assertEqual(result["reason"], "no_spike")
        self.assertEqual(result["confidence"], "none")
        self.assertEqual(result["current_baseline"], 4.0)
        self.assertIsNone(result["predicted_spike_at"])

    def test_missing_minutes_preserve_elapsed_gaps(self):
        self.write_export((29979355, 29979356, 29979358, 29979360, 29979361))
        self.assert_rhythm_at("2027-01-01T00:01:00Z", "2027-01-01T00:04:00.000Z")
        # With a slope of one per elapsed minute, two missing rows must leave
        # the predictions on the same line.
        history = pd.DataFrame({
            "epoch_minute": [29979355, 29979356, 29979358, 29979360, 29979361],
            "request_count": [1, 2, 4, 6, 7],
        })
        future, predictions = worker.forecast_next(history)
        self.assertEqual(future.tolist(), [29979362, 29979363, 29979364, 29979365, 29979366])
        for actual, expected in zip(predictions, (8, 9, 10, 11, 12), strict=True):
            self.assertAlmostEqual(actual, expected)

    def test_invalid_exports_are_rejected_before_forecasting(self):
        v3_header = 'v3,"synthetic","/api/data"\nepoch_minute,request_count\n'
        for content in (
            'v2,"synthetic","/api/data"\nminute,request_count\n1438,1\n',
            v3_header.replace("v3,", "v4,"),
            v3_header.replace("epoch_minute", "minute"),
            *(v3_header + rows for rows in (
                "29979358,1\n29979358,2\n", "29979359,1\n29979358,2\n",
                "29979358.5,1\n", "29979358,1.5\n", "-1,1\n",
                "9999999999,1\n", "29979358,2147483648\n", "29979358,0\n",
                "29979358,NaN\n", "inf,1\n", "29979358,1,2\n", "29979358\n",
            )),
        ):
            with self.subTest(content=content):
                self.export_path.write_text(content, encoding="utf-8")
                with patch.object(worker, "find_next_rush") as detect:
                    with self.assertRaises(ValueError):
                        self.forecast_at("2027-01-01T00:02:00Z")
                    detect.assert_not_called()
                self.assertFalse(self.forecast_path.exists())

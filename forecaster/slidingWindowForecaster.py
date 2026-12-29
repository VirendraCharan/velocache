import pandas as pd
import numpy as np
import os
import csv
import hashlib
import re
import tempfile
from pathlib import Path
SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))

from sklearn.linear_model import LinearRegression

def forecast_next(df, window_size=15, steps_ahead=5):
    recent = df.tail(window_size)
    X = recent["minute"].values.reshape(-1, 1)
    y = recent["request_count"].values

    model = LinearRegression()
    model.fit(X, y)

    last_minute = recent["minute"].values[-1]
    future_minutes = np.array([last_minute + i for i in range(1, steps_ahead + 1)]).reshape(-1, 1)
    predictions = model.predict(future_minutes)

    return future_minutes.flatten(), predictions

import json
from datetime import datetime, timedelta

def find_next_rush(df):
    counts = df["request_count"]
    if len(df) < 5 or counts.max() < 1.5 * counts.min():
        return None

    peak_level = counts.max() * 0.8
    peak_minutes = df[counts >= peak_level]["minute"].tolist()

    rush_starts = []
    previous = None
    for minute in peak_minutes:
        if previous is None or minute - previous > 1:
            rush_starts.append(minute)
        previous = minute

    if len(rush_starts) < 2:
        return None

    interval = rush_starts[-1] - rush_starts[-2]
    return int(rush_starts[-1] + interval)

def identity_digest(tenant, endpoint):
    digest = hashlib.sha256()
    for value in (tenant, endpoint):
        data = value.encode("utf-8")
        digest.update(len(data).to_bytes(4, "big"))
        digest.update(data)
    return digest.hexdigest()


def run_forecast(csv_path):
    with csv_path.open(encoding="utf-8", newline="") as source:
        version, tenant_id, endpoint_name = next(csv.reader(source, strict=True))
        if version != "v2" or not tenant_id.strip() or not endpoint_name:
            raise ValueError("Invalid identity metadata")
        digest = identity_digest(tenant_id, endpoint_name)
        if csv_path.name != digest + "-export.csv":
            raise ValueError("Export identity mismatch")
        df = pd.read_csv(source)
        if list(df.columns) != ["minute", "request_count"]:
            raise ValueError("Unexpected export header")

    if len(df) < 5:
        result = {
            "tenant_id": tenant_id,
            "endpoint": endpoint_name,
            "predicted_spike_at": None,
            "confidence": "low",
            "reason": "insufficient_history",
            "generated_at": datetime.now().isoformat()
        }
    else:
        baseline = df["request_count"].tail(15).mean()
        spike_minute = find_next_rush(df)
        method = "rhythm" if spike_minute is not None else None

        if spike_minute is None:
            future_minutes, predictions = forecast_next(df)
            spike_threshold = baseline * 1.5
            for minute, pred in zip(future_minutes, predictions):
                if pred > spike_threshold:
                    spike_minute = int(minute)
                    method = "trend"
                    break

        spike_at = None
        if spike_minute is not None:
            midnight = datetime.now().replace(hour=0, minute=0, second=0, microsecond=0)
            spike_at = (midnight + timedelta(minutes=spike_minute)).isoformat()

        result = {
            "tenant_id": tenant_id,
            "endpoint": endpoint_name,
            "predicted_spike_at": spike_at,
            "confidence": "high" if method == "rhythm" else "low" if method == "trend" else "none",
            "method": method if method is not None else "none",
            "current_baseline": round(baseline, 1),
            "generated_at": datetime.now().isoformat()
        }

    output = csv_path.with_name(digest + "-forecast.json")
    with tempfile.NamedTemporaryFile(dir=csv_path.parent, suffix=".tmp", mode="w",
                                    encoding="utf-8", delete=False) as stream:
        temp = Path(stream.name)
        try:
            json.dump(result, stream, indent=2, allow_nan=False)
            stream.close()
            os.replace(temp, output)
        finally:
            temp.unlink(missing_ok=True)
    return result


def run_all_exports():
    for path in (Path(SCRIPT_DIR) / "v2").glob("*-export.csv"):
        if not re.fullmatch(r"[0-9a-f]{64}-export\.csv", path.name) or path.is_symlink():
            continue
        try:
            run_forecast(path)
        except Exception as error:
            print("Skipping export", path.name, type(error).__name__)


if __name__ == "__main__":
    run_all_exports()

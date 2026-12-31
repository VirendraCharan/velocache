import csv
import hashlib
import json
import os
import re
import tempfile
from datetime import datetime, timedelta, timezone
from pathlib import Path

import numpy as np
import pandas as pd
from sklearn.linear_model import LinearRegression

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
EXPORT_COLUMNS = ["epoch_minute", "request_count"]
UNIX_EPOCH = datetime(1970, 1, 1, tzinfo=timezone.utc)
MAX_EPOCH_MINUTE = (datetime.max.replace(tzinfo=timezone.utc) - UNIX_EPOCH) // timedelta(minutes=1)
MAX_REQUEST_COUNT = 2**31 - 1
MAX_OBSERVATION_AGE = timedelta(minutes=15)


def forecast_next(df, window_size=15, steps_ahead=5):
    recent = df.tail(window_size)
    minutes = recent["epoch_minute"].to_numpy()
    last_minute = minutes[-1]
    X = (minutes - last_minute).reshape(-1, 1)
    y = recent["request_count"].values

    model = LinearRegression()
    model.fit(X, y)

    offsets = np.arange(1, steps_ahead + 1)
    predictions = model.predict(offsets.reshape(-1, 1))

    return last_minute + offsets, predictions


def find_next_rush(df):
    counts = df["request_count"]
    if len(df) < 5 or counts.max() < 1.5 * counts.min():
        return None

    peak_level = counts.max() * 0.8
    peak_minutes = df[counts >= peak_level]["epoch_minute"].tolist()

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


def read_export(csv_path):
    with csv_path.open(encoding="utf-8", newline="") as source:
        reader = csv.reader(source, strict=True)
        metadata = next(reader, [])
        if len(metadata) != 3:
            raise ValueError("Invalid identity metadata")
        version, tenant_id, endpoint_name = metadata
        if version != "v3":
            raise ValueError("Unsupported export schema")
        if not tenant_id.strip() or not endpoint_name:
            raise ValueError("Invalid identity metadata")
        digest = identity_digest(tenant_id, endpoint_name)
        if csv_path.name != digest + "-export.csv":
            raise ValueError("Export identity mismatch")
        if next(reader, []) != EXPORT_COLUMNS:
            raise ValueError("Unexpected export header")

        rows = []
        previous_minute = -1
        for row in reader:
            if len(row) != 2 or any(not re.fullmatch(r"[0-9]{1,10}", value) for value in row):
                raise ValueError("Invalid epoch minute or request count")
            minute, count = map(int, row)
            if minute > MAX_EPOCH_MINUTE or not 1 <= count <= MAX_REQUEST_COUNT:
                raise ValueError("Epoch minute or request count out of range")
            if minute <= previous_minute:
                raise ValueError("Epoch minutes must be strictly increasing")
            rows.append((minute, count))
            previous_minute = minute
    return tenant_id, endpoint_name, digest, pd.DataFrame(rows, columns=EXPORT_COLUMNS)


def epoch_minute_as_utc(minute):
    if not 0 <= minute <= MAX_EPOCH_MINUTE:
        raise ValueError("Prediction falls outside the supported timestamp range")
    return UNIX_EPOCH + timedelta(minutes=int(minute))


def utc_timestamp(instant):
    return instant.isoformat(timespec="milliseconds").replace("+00:00", "Z")


def run_forecast(csv_path, *, now=None):
    tenant_id, endpoint_name, digest, df = read_export(csv_path)
    generated_at = datetime.now(timezone.utc) if now is None else now
    if generated_at.utcoffset() is None:
        raise ValueError("Generation time must be timezone-aware")
    generated_at = generated_at.astimezone(timezone.utc)
    generated_at = generated_at.replace(microsecond=generated_at.microsecond // 1000 * 1000)
    latest = epoch_minute_as_utc(df["epoch_minute"].iat[-1]) if len(df) else None
    result = {
        "schema_version": 3,
        "tenant_id": tenant_id,
        "endpoint": endpoint_name,
        "latest_observed_at": utc_timestamp(latest) if latest is not None else None,
        "generated_at": utc_timestamp(generated_at),
        "predicted_spike_at": None,
        "confidence": "none",
        "method": "none",
        "current_baseline": None,
        "reason": None,
    }

    if latest is not None and latest > generated_at:
        result["reason"] = "future_observations"
    elif latest is not None and generated_at - latest > MAX_OBSERVATION_AGE:
        result["reason"] = "stale_observations"
    elif len(df) < 5:
        result.update(confidence="low", reason="insufficient_history")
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

        result["current_baseline"] = round(float(baseline), 1)
        if spike_minute is not None:
            result.update(
                predicted_spike_at=utc_timestamp(epoch_minute_as_utc(spike_minute)),
                confidence="high" if method == "rhythm" else "low",
                method=method,
            )
        else:
            result["reason"] = "no_spike"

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
    for path in (Path(SCRIPT_DIR) / "v3").glob("*-export.csv"):
        if not re.fullmatch(r"[0-9a-f]{64}-export\.csv", path.name) or path.is_symlink():
            continue
        try:
            run_forecast(path)
        except Exception as error:
            print("Skipping export", path.name, type(error).__name__)


if __name__ == "__main__":
    run_all_exports()

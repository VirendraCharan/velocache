"""Windows host entry point. No benchmark commands are issued by status or export."""
import argparse
from contextlib import contextmanager
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import time
import uuid

from analysis import END, MODES, PROTOCOL, aggregate, require
from evidence import digest, fingerprint, inventory, load, now, seal, verify, write
import runtime

LOCAL = Path("D:/VeloCache-Benchmarks/Phase-4")
PUBLIC = runtime.ROOT / "benchmarks/results/phase-4"
ID = r"p4-\d{8}T\d{6}Z-[a-f0-9]{8}-[a-f0-9]{12}"


class Locked(RuntimeError):
    pass


@contextmanager
def exclusive(root):
    # Kernel ownership ends automatically when the process exits. Never delete a lock file.
    with (root / "execution.lock").open("a+b") as f:
        if not f.tell():
            f.write(b"0")
            f.flush()
        f.seek(0)
        try:
            if os.name == "nt":
                import msvcrt
                msvcrt.locking(f.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl
                fcntl.flock(f.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as exc:
            raise Locked("experiment locked") from exc
        yield


def plan(kind):
    return [dict(round=i + 1, mode=m, slot=f"r{i+1}-{m}") for i in range(1 if kind == "pilot" else 3)
            for m in MODES[i:] + MODES[:i]]


def initialize(base, kind, contract):
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    name = f"p4-{stamp}-{contract['commit'][:8]}-{uuid.uuid4().hex[:12]}"
    root = base / name
    root.mkdir(parents=True)
    manifest = dict(id=name, kind=kind, created=now(), plan=plan(kind), contract=contract)
    write(root / "experiment.json", manifest)
    write(root / "identity.json", fingerprint(manifest))
    return root


def read_manifest(root):
    doc = load(root / "experiment.json")
    require(doc["id"] == root.name and fingerprint(doc) == load(root / "identity.json")
            and doc["plan"] == plan(doc["kind"]), "experiment integrity")
    require(doc["contract"].get("protocol") == PROTOCOL, "unsupported protocol, use original harness")
    return doc


def show_status(root):
    try:
        with exclusive(root):
            records = status(root, read_manifest(root))
    except Locked:
        records = status(root, read_manifest(root))
        for record in records:
            if record["state"] == "interrupted" and "interrupted" not in record["attempts"][-1]["stages"]:
                record["state"] = record["attempts"][-1]["state"] = "in-progress or pending recovery"
    print(json.dumps(records, indent=2))


def mark(path, label):
    write(path / "states" / (label + ".json"), dict(state=label, at=now()))


def inspect_attempt(path, doc, slot):
    try:
        if not (path / "receipt.json").exists():
            if (path / "states/valid.json").exists():
                return "corrupt", None
            if (path / "states/invalid.json").exists():
                return "invalid", None
            return "interrupted", None
        meta = load(path / "manifest.json")
        uid = path.name.split("-")[-1]
        require(meta["project"] == "vc4-" + uid and
                meta["tenants"] == [f"vc4-{uid}-{i}" for i in range(3)], "attempt identity")
        require(meta["identity"] == fingerprint(doc) and meta["attempt"] == path.name
                and all(meta[k] == v for k, v in slot.items()), "wrong experiment")
        result = verify(path)
        return ("valid" if result["valid"] else "invalid"), result
    except (OSError, ValueError, KeyError, IndexError, TypeError, AttributeError, OverflowError):
        return "corrupt", None


def status(root, doc):
    records = []
    for slot in doc["plan"]:
        folder = root / slot["slot"]
        paths = sorted(folder.glob("attempt-*"))
        attempts = []
        for path in paths:
            require(path.is_dir() and not path.is_symlink()
                    and re.fullmatch(r"attempt-\d{4}-[0-9a-f]{32}", path.name), "unsafe attempt path")
            state, result = inspect_attempt(path, doc, slot)
            stages = sorted(p.stem for p in (path / "states").glob("*.json"))
            detail = None
            if state == "invalid" and result is None:
                try:
                    detail = load(path / "states/invalid.json")["reason"]
                except (ValueError, KeyError, OSError, TypeError):
                    state = "corrupt"
            attempts.append(dict(id=path.name, state=state, result=result, stages=stages, reason=detail))
        state = attempts[-1]["state"] if attempts else "pending"
        if any(a["state"] == "valid" for a in attempts[:-1]):
            state = "conflict"
        records.append(dict(**slot, state=state, attempts=attempts))
    return records


def execute(root, doc, record, current, runner, clock=None):
    require(current == doc["contract"], "configuration drift")
    slot = next(s for s in doc["plan"] if s["slot"] == record["slot"])
    folder = root / slot["slot"]
    uid = uuid.uuid4().hex
    attempt = f"attempt-{len(record['attempts']) + 1:04d}-{uid}"
    epoch = (int((clock or time.time)() + 90) // 60 + 1) * 60
    require(epoch % 86400 + END + 60 < 86400, "avoid UTC midnight")
    meta = dict(**slot, attempt=attempt, project="vc4-" + uid, epochMs=epoch * 1000,
                tenants=[f"vc4-{uid}-{i}" for i in range(3)], identity=fingerprint(doc))
    path = folder / attempt
    require(folder.resolve().parent == root.resolve(), "unsafe slot path")
    path.mkdir(parents=True)
    (path / "states").mkdir()
    write(path / "manifest.json", meta)
    write(path / "session.json", runtime.environment())
    mark(path, "allocated")
    try:
        runner(path, meta, current["images"], lambda label: mark(path, label))
        mark(path, "validating")
        seal(path)
        state, result = inspect_attempt(path, doc, slot)
        require(state != "corrupt", "verification failed")
        mark(path, state)
        return result["valid"]
    except BaseException as exc:
        # Retain incomplete evidence. Never store external command arguments or response text.
        interrupted = isinstance(exc, (KeyboardInterrupt, SystemExit))
        label = "interrupted" if interrupted else "invalid"
        write(path / "states" / (label + ".json"), dict(state=label, at=now(), error=type(exc).__name__,
              reason=(str(exc) if type(exc) is ValueError and re.fullmatch("[a-z ]{2,48}", str(exc))
                      else "execution or evidence failure"), files=inventory(path)))
        raise


def schedule_runs(root, doc, records, action, selected, retry, current, runner=runtime.run, refresh=None):
    require(current == doc["contract"], "configuration drift")
    if action == "one":
        require(selected in {r["slot"] for r in records}, "unknown slot")
        records = [r for r in records if r["slot"] == selected]
    if action == "run":
        require(all(r["state"] == "pending" for r in records), "use resume for existing experiment")
    if retry:
        require(any(r["state"] in ("interrupted", "invalid", "corrupt")
                    and r["attempts"][-1]["id"] == retry for r in records), "invalid retry id")
    for record in records:
        if record["state"] == "valid":
            continue
        if record["state"] != "pending":
            require(record["state"] in ("interrupted", "invalid", "corrupt")
                    and retry == record["attempts"][-1]["id"], "explicit retry required")
            retry = None
        if refresh:
            current = refresh()
        require(execute(root, doc, record, current, runner), "invalid attempt; inspect before retry")


def export(root, doc, records, dest):
    # Never copy logs, environment dictionaries, secrets, or raw k6 tags into the repository.
    output = dest / root.name / uuid.uuid4().hex
    output.mkdir(parents=True)
    runs = []
    for record in records:
        for item in record["attempts"]:
            result = item["result"] or dict(valid=False, reasons=[item["state"]])
            runs.append(dict(round=record["round"], mode=record["mode"], attempt=item["id"], **result))
            if item["state"] == "valid":
                path = root / record["slot"] / item["id"]
                rows = [json.loads(line) for line in (path / "data-samples.ndjson").read_text().splitlines()]
                write(output / (item["id"] + ".json"), rows)
    c = doc["contract"]
    metadata = {k: c[k] for k in ("commit", "dirty", "workload", "protocol", "cpus", "memoryBytes",
               "docker", "compose", "python", "cpu", "host", "resourceMiB", "resourceCPUs", "heapMiB",
               "ttlSeconds", "ramKiB", "cpuModel") if k in c}
    metadata["imageIds"] = {s: info["id"] for s, info in c["images"].items()}
    write(output / "manifest.json", dict(experiment=root.name, kind=doc["kind"], environment=metadata,
          complete=all(r["state"] == "valid" for r in records), protocolHash=fingerprint(c)))
    write(output / "comparison.json", aggregate(runs))
    write(output / "checksums.json", inventory(output))
    return output


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["init", "status", "run", "resume", "one", "export"])
    parser.add_argument("id", nargs="?")
    parser.add_argument("--kind", choices=["pilot", "full"])
    parser.add_argument("--images", type=Path)
    parser.add_argument("--slot")
    parser.add_argument("--retry", help="exact failed attempt ID, after resource review")
    parser.add_argument("--approved", action="store_true")
    args = parser.parse_args()
    if args.action == "init":
        require(args.kind and args.images, "supply kind and images")
        print(initialize(LOCAL, args.kind, runtime.contract(load(args.images))).name)
        return
    require(re.fullmatch(ID, args.id or ""), "invalid experiment ID")
    root = LOCAL / args.id
    require(root.resolve().parent == LOCAL.resolve(), "unexpected path")
    if args.action == "status":
        return show_status(root)
    with exclusive(root):
        doc = read_manifest(root)
        records = status(root, doc)
        if args.action == "export":
            print(export(root, doc, records, PUBLIC))
        else:
            require(args.approved, "execution requires mentor approval")
            images = {s: v["ref"] for s, v in doc["contract"]["images"].items()}
            for r in records:
                for a in r["attempts"]:
                    project = "vc4-" + a["id"].split("-")[-1]
                    require(not any(i["State"]["Running"] for i in runtime.containers(project).values()),
                            "previous attempt still active")
            schedule_runs(root, doc, records, args.action, args.slot, args.retry, runtime.contract(images),
                          refresh=lambda: runtime.contract(images))


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        # Print controlled errors only. Do not dump subprocess inputs.
        reason = str(exc) if type(exc) in (ValueError, RuntimeError) and re.fullmatch(
            r"[a-zA-Z0-9 ;:.-]{1,90}", str(exc)) else type(exc).__name__
        raise SystemExit("Stopped: " + reason) from None

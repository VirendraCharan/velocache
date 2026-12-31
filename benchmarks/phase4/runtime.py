"""Only this adapter invokes external commands. No pulls, builds, deletes or shared services."""
import json
import os
import platform
import re
import secrets
import shutil
import subprocess
import time
from pathlib import Path

from analysis import END, CFG, PROTOCOL, require
from evidence import SERVICES, digest, now, safe_log, write

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
COMPOSE = HERE / "compose.benchmark.yml"
VOLUMES = {"pg", "rd", "forecast"}
FORECAST_DIRECTORY = "/app/forecaster/v3"
MEMORY = dict(app=1536, redis=256, postgres=512, forecaster=1024, collector=256, k6=768)
CPUS = dict(app=2, redis=0.5, postgres=1, forecaster=1, collector=0.5, k6=1)


def command(*args, env=None, timeout=30, logs=False):
    result = subprocess.run(args, cwd=ROOT, env=env, capture_output=True, timeout=timeout)
    if result.returncode:
        # Never forward Compose interpolation, inspection output, or secrets to exceptions.
        raise RuntimeError("external command failed: " + args[0] + " " + args[1])
    data = result.stdout + (result.stderr if logs else b"")
    return data.decode("utf8", errors="replace").strip()


def docker(*args, **kwargs):
    return command("docker", *args, **kwargs)


def environment():
    result = dict(recordedAt=now(), freeBytes=shutil.disk_usage(ROOT).free,
                  host=platform.platform(), processors=os.cpu_count(), cpu=platform.processor())
    if os.name == "nt":
        result.update(json.loads(command("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
            "$os=Get-CimInstance Win32_OperatingSystem; "
            "@{cpuModel=(Get-CimInstance Win32_Processor).Name; "
            "ramKiB=$os.TotalVisibleMemorySize; freeRamKiB=$os.FreePhysicalMemory; "
            "batteryStatus=(Get-CimInstance Win32_Battery).BatteryStatus} | ConvertTo-Json -Compress")))
    return result


def source_hashes():
    # Docker copies src, and Maven -DskipTests still compiles test sources.
    sources = [ROOT / name for name in ("pom.xml", "Dockerfile", ".dockerignore",
               "forecaster/Dockerfile", "forecaster/.dockerignore", "forecaster/requirements.txt",
               "forecaster/slidingWindowForecaster.py", "forecaster/run_forecaster_loop.py")]
    files = command("git", "--no-optional-locks", "ls-files", "-z", "--cached", "--others",
                    "--exclude-standard", "--", "src")
    for name in files.split("\0"):
        if not name or name == "src/main/resources/application.properties":
            continue
        path = ROOT / name
        if path.is_file():
            sources.append(path)
    sources += [p for p in HERE.iterdir() if p.suffix in (".py", ".js", ".yml", ".json")]
    return {name: digest(ROOT / name) for name in sorted(p.relative_to(ROOT).as_posix() for p in sources)}


def contract(images):
    require(set(images) == set(SERVICES), "six pinned images required")
    head = command("git", "--no-optional-locks", "rev-parse", "HEAD")
    dirty = command("git", "--no-optional-locks", "status", "--porcelain", "-uall")
    ids = {}
    for service, ref in images.items():
        require(re.fullmatch(r"[a-z0-9][a-z0-9._/-]*(:[A-Za-z0-9_.-]+|@sha256:[a-f0-9]{64})", ref)
                and not ref.endswith(":latest") and "REPLACE_" not in ref, "explicit local image tag or digest required")
        info = json.loads(docker("image", "inspect", ref))[0]
        labels = info["Config"].get("Labels") or {}
        if service in ("app", "forecaster"):
            require(labels.get("org.opencontainers.image.revision") == head, "image revision mismatch")
        ids[service] = dict(ref=ref, id=info["Id"], version=labels.get("org.opencontainers.image.version"),
                            versions=[e for e in info["Config"]["Env"] or [] if e.split("=")[0] in
                                      ("JAVA_VERSION", "PG_VERSION", "REDIS_VERSION", "PYTHON_VERSION")])
    info = json.loads(docker("info", "--format", "{{json .}}"))
    hardware = environment()
    require(info["OSType"] == "linux", "Linux container engine required")
    return dict(protocol=PROTOCOL, commit=head, dirty=bool(dirty), images=ids, workload=CFG,
                workerRequirements=(ROOT / "forecaster/requirements.txt").read_text().splitlines(),
                cpuModel=hardware.get("cpuModel"), ramKiB=hardware.get("ramKiB"),
                resourceMiB=MEMORY, resourceCPUs=CPUS,
                heapMiB=[512, 768], ttlSeconds=120,
                sourceHashes=source_hashes(),
                host=platform.platform(), python=platform.python_version(), cpu=platform.processor(),
                docker=info["ServerVersion"], cpus=info["NCPU"], memoryBytes=info["MemTotal"],
                compose=docker("compose", "version", "--short"))


def validate_config(config, project, paths, images):
    require(re.fullmatch("vc4-[a-f0-9]{32}", project) and config["name"] == project, "unsafe project")
    require(set(config["services"]) == set(SERVICES), "unexpected services")
    for group, keys in (("volumes", VOLUMES), ("networks", {"isolated"})):
        require(set(config[group]) == keys, "unexpected resource")
        for key, resource in config[group].items():
            require(resource["name"] == project + "_" + key and not resource.get("external")
                    and resource.get("driver", "local" if group == "volumes" else "bridge") ==
                    ("local" if group == "volumes" else "bridge")
                    and not resource.get("driver_opts") and resource["labels"]["vc4.attempt"] == project,
                    "unsafe shared resource")
    require(config["networks"]["isolated"]["internal"], "network must be internal")
    require(config["services"]["app"].get("environment", {}).get("VELOCACHE_FORECAST_DIRECTORY")
            == FORECAST_DIRECTORY, "unexpected forecast directory")
    allowed = {
        "postgres": {"/var/lib/postgresql/data": "pg"}, "redis": {"/data": "rd"},
        "app": {FORECAST_DIRECTORY: "forecast"}, "forecaster": {FORECAST_DIRECTORY: "forecast"},
        "collector": {"/forecast": "forecast", "/evidence": paths / "counters"},
        "k6": {"/evidence": paths / "samples"}}
    for name, files in (("collector", ("collector.py", "analysis.py", "workload.json")),
                        ("k6", ("workload.js", "workload.json"))):
        for file in files:
            allowed[name]["/harness/" + file] = HERE / file
    for name, service in config["services"].items():
        require(service["image"] == images[name]["ref"] and service["labels"]["vc4.attempt"] == project
                and set(service["networks"]) == {"isolated"} and not any(service.get(k) for k in
                ("ports", "container_name", "network_mode", "volumes_from", "privileged", "build")),
                "unsafe service")
        for mount in service["volumes"]:
            target = mount["target"]
            require(target in allowed[name], "unexpected mount target")
            expected = allowed[name].pop(target)
            read_only = target.startswith("/harness/") or (name == "collector" and target == "/forecast")
            require(mount.get("read_only", False) is read_only, "unexpected mount access")
            if isinstance(expected, Path):
                require(mount["type"] == "bind" and Path(mount["source"]).resolve() == expected, "unexpected bind")
            else:
                require(mount["type"] == "volume" and mount["source"] == expected, "unexpected volume")
        require(not allowed[name], "missing mount")


def containers(project):
    ids = docker("ps", "-aq", "--no-trunc", "--filter", "label=vc4.attempt=" + project).splitlines()
    if not ids:
        return {}
    result = {}
    for item in json.loads(docker("inspect", *ids)):
        labels = item["Config"]["Labels"]
        service = labels["com.docker.compose.service"]
        require(labels["com.docker.compose.project"] == project and labels["vc4.attempt"] == project
                and service in SERVICES and service not in result, "ownership mismatch")
        result[service] = item
    return result


def untouched(project):
    for args in (("volume", "ls"), ("network", "ls"), ("ps", "-a")):
        require(project not in docker(*args, "--format", "{{.Name}}" if args[0] != "ps" else "{{.Names}}"),
                "resource name collision")
    require(not docker("ps", "-aq", "--filter", "label=com.docker.compose.project=" + project),
            "project collision")


def check_ownership(project):
    for kind, names in (("volume", VOLUMES), ("network", {"isolated"})):
        for suffix in names:
            name = project + "_" + suffix
            item = json.loads(docker(kind, "inspect", name))[0]
            require(item["Name"] == name and item["Labels"]["vc4.attempt"] == project
                    and item["Labels"]["com.docker.compose.project"] == project, "resource ownership")
            if kind == "volume":
                require(item["Driver"] == "local" and not item.get("Options"), "unsafe volume")
            else:
                require(item["Internal"], "unsafe network")


def run(path, meta, images, mark):
    project = meta["project"]
    for sub in ("samples", "counters"):
        (path / sub).mkdir()
    keys = {"VC_" + key: secrets.token_hex(32) for key in ("DB", "OPS", "JWT", "DEV")}
    env = {k: v for k, v in os.environ.items() if not k.startswith(("COMPOSE_", "VC_"))}
    env.update(keys, COMPOSE_DISABLE_ENV_FILE="1", VC_PROJECT=project, VC_MODE=meta["mode"],
               VC_START=str(meta["epochMs"]), VC_WARM=str(meta["mode"] == "predictive-warming").lower(),
               VC_TENANTS=",".join(meta["tenants"]), VC_COUNTERS=(path / "counters").as_posix(),
               VC_SAMPLES=(path / "samples").as_posix())
    env.update({"VC_" + k.upper(): v["ref"] for k, v in images.items()})

    def compose(*args):
        return docker("compose", "-p", project, "-f", str(COMPOSE), *args, env=env, timeout=75)

    validate_config(json.loads(compose("config", "--format", "json")), project, path, images)
    untouched(project)
    owned = {}
    try:
        mark("provisioning")
        compose("create", "--no-build", "--pull", "never")
        check_ownership(project)
        created = containers(project)
        require(set(created) == set(SERVICES), "incomplete stack")
        for name, item in created.items():
            require(item["Image"] == images[name]["id"], "image changed")
            limits = item["HostConfig"]
            require(limits["Memory"] == MEMORY[name] * 1024**2
                    and limits["NanoCpus"] == CPUS[name] * 10**9
                    and not limits["PortBindings"] and not limits["PublishAllPorts"],
                    "unexpected resource limits or published ports")
            owned[name] = item["Id"]
        write(path / "ownership.json", dict(attempt=meta["attempt"], project=project, containers=owned))
        require(time.time() < meta["epochMs"] / 1000 - 20, "insufficient setup window")
        compose("start")
        mark("started")
        last = time.time()
        training = False
        measuring = False
        while True:
            current = time.time()
            require(0 <= current - last < 15, "clock jump or interruption")
            last = current
            elapsed = current - meta["epochMs"] / 1000
            if not training and elapsed >= 0:
                mark("training")
                training = True
            require(elapsed < END + 35, "attempt timeout")
            items = containers(project)
            require({s: i["Id"] for s, i in items.items()} == owned, "container changed")
            state = {s: dict(containerId=i["Id"], project=i["Config"]["Labels"]["vc4.attempt"],
                             status=i["State"]["Status"], exit=i["State"]["ExitCode"],
                             oom=i["State"]["OOMKilled"], restarts=i["RestartCount"])
                     for s, i in items.items()}
            if all(state[s]["status"] == "exited" for s in ("k6", "collector")) or any(
                    v["exit"] or v["oom"] or v["restarts"] or
                    (s not in ("k6", "collector") and v["status"] != "running") for s, v in state.items()):
                write(path / "runtime.json", state)
                break
            if not measuring and (path / "counters/start.json").exists():
                mark("measurement")
                measuring = True
            time.sleep(3)
    finally:
        # Only stop exact newly created IDs. Leave all containers and volumes for owner review.
        if owned:
            try:
                for name, cid in owned.items():
                    try:
                        text = docker("logs", "--timestamps", cid, logs=True)
                        with (path / (name + ".log")).open("x", encoding="utf8") as f:
                            f.write(safe_log(text, keys.values()))
                    except (RuntimeError, subprocess.TimeoutExpired):
                        # Continue collecting the other logs. A missing log prevents sealing.
                        continue
            finally:
                docker("stop", "--time", "10", *owned.values(), timeout=90)

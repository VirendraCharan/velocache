"""One approved scheduling repetition. Never build, pull or remove resources."""
import argparse
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import time
import uuid

from check import FILES, IMAGES, check, digest, load, profile, require

HERE = Path(__file__).resolve().parent
BASE = Path("D:/VeloCache-Scheduling")
LIMITS = {"app": (500_000_000, 256), "k6": (1_000_000_000, 768)}


def write(path, value):
    with path.open("x", encoding="utf8") as stream:
        json.dump(value, stream, indent=2, sort_keys=True, allow_nan=False)
        stream.write("\n")


def docker(*args, timeout=20, env=None):
    # Capture privately. Never echo raw inspect, interpolation, environment or command errors.
    result = subprocess.run(["docker", *args], capture_output=True, text=True, timeout=timeout, env=env)
    require(result.returncode == 0, "docker " + args[0] + " failed")
    return result.stdout.strip()


def inspect(project, service, cid):
    item = json.loads(docker("inspect", cid))[0]
    labels = item["Config"]["Labels"]
    require(item["Id"] == cid and labels["vc4.schedule"] == labels["com.docker.compose.project"] == project
            and labels["com.docker.compose.service"] == service and item["Image"] == IMAGES[service][1],
            "container ownership or image")
    host = item["HostConfig"]
    cpu, mib = LIMITS[service]
    require(host["NanoCpus"] == cpu and host["Memory"] == mib * 1024**2 and host["ReadonlyRootfs"]
            and not host["Privileged"] and not host["PortBindings"]
            and host["NetworkMode"] == project + "_isolated", "resource or network mismatch")
    state = item["State"]
    return dict(id=cid, image=item["Image"], status=state["Status"], exit=state["ExitCode"],
                oom=state["OOMKilled"], restarts=item["RestartCount"],
                health=state.get("Health", {}).get("Status"))


def discover(folder, project):
    """Snapshot each resource independently, including after a failed Compose create."""
    report = dict(project=project, containers={}, candidates={}, errors={})
    try:
        network = json.loads(docker("network", "inspect", project+"_isolated"))[0]
        require(network["Internal"] and network["Labels"]["vc4.schedule"] == project
                and network["Labels"]["com.docker.compose.project"] == project, "network ownership")
        report["network"] = network["Id"]
    except Exception as exc:
        report["errors"]["network"] = type(exc).__name__
    for name in IMAGES:
        try:
            cid = docker("ps", "-aq", "--no-trunc", "--filter", "label=vc4.schedule="+project,
                         "--filter", "label=com.docker.compose.service="+name)
            # A candidate alone never authorizes stop or removal.
            report["candidates"][name] = [v for v in cid.splitlines() if re.fullmatch("[a-f0-9]{64}", v)]
            require(re.fullmatch("[a-f0-9]{64}", cid), "missing or ambiguous container")
            report["containers"][name] = inspect(project, name, cid)
        except Exception as exc:
            report["errors"][name] = type(exc).__name__
    write(folder/"provision.json", report)
    return report


def shutdown(folder, project, ids):
    """Keep failures local to a service and record both outcomes before returning."""
    states = {}
    for name in ("k6", "app"):
        if name not in ids:
            continue
        cid = ids[name]
        try:
            state = inspect(project, name, cid)
            if state["status"] == "running":
                docker("stop", "--time", "8", cid)
                state = inspect(project, name, cid)
                require(state["status"] == "exited", "stop incomplete")
            states[name] = state
        except Exception as exc:
            states[name] = dict(id=cid, error=type(exc).__name__)
    write(folder/"runtime.json", states)
    return all("error" not in s for s in states.values())


def prepare(folder, project, full=False):
    if full:
        import full_check
    inputs = folder / "inputs"
    for directory in (inputs, folder/"receiver", folder/"samples"):
        directory.mkdir()
    config_name = "workload.json" if full else "short.json"
    for name in (full_check.FILES if full else FILES):
        source = HERE.parent/name if name in ("workload.js", "workload.json") else HERE/name
        shutil.copyfile(source, inputs/name)
    if full:
        hashes = full_check.inputs(inputs)
    else:
        profile(load(inputs/config_name))
        hashes = {name: digest(inputs/name) for name in FILES}
    write(folder/"inputs.json", hashes)
    require(not docker("ps", "-aq", "--filter", "label=com.docker.compose.project=" + project)
            and project not in docker("network", "ls", "--format", "{{.Name}}")
            and project not in docker("ps", "-a", "--format", "{{.Names}}"), "resource collision")
    images = {}
    for service, (ref, expected) in IMAGES.items():
        actual = docker("image", "inspect", "--format", "{{.Id}}", ref)
        require(actual == expected, "local image mismatch: " + service)
        images[service] = dict(ref=ref, id=actual)
    epoch = (int(time.time()+(70 if full else 60))//60+1)*60000
    tenants = [project+"-"+str(i) for i in range(3)]
    env = {k: v for k, v in os.environ.items() if not k.startswith(("SCHED_", "COMPOSE_", "VC_", "K6_"))}
    env.update(COMPOSE_DISABLE_ENV_FILE="1", SCHED_PROJECT=project, SCHED_START=str(epoch),
               SCHED_PROFILE=config_name, SCHED_TENANTS=",".join(tenants), SCHED_ROOT=folder.as_posix(),
               SCHED_DEV=secrets.token_hex(32))
    request = dict(project=project, tenants=tenants, protocol=2, epochMs=epoch, hashes=hashes, images=images,
                   profile="full" if full else "short")
    write(folder/"plan.json", request)
    compose = ("compose", "-p", project, "-f", str(inputs/"compose.yml"), "--project-directory", str(folder))
    config = json.loads(docker(*compose, "config", "--format", "json", env=env))
    require(config["name"] == project and set(config["services"]) == set(IMAGES)
            and not config.get("volumes") and set(config["networks"]) == {"isolated"}
            and config["networks"]["isolated"]["internal"]
            and config["networks"]["isolated"]["name"] == project+"_isolated", "compose isolation")
    expected = {"app": {"/inputs/receiver.py": inputs/"receiver.py", "/out": folder/"receiver"},
                "k6": {"/inputs/workload.js": inputs/"workload.js", "/inputs/workload.json": inputs/config_name,
                       "/out": folder/"samples"}}
    for name, service in config["services"].items():
        require(service["image"] == IMAGES[name][0] and service["pull_policy"] == "never"
                and not any(service.get(k) for k in ("build", "privileged", "ports", "network_mode"))
                and set(service["networks"]) == {"isolated"}, "unsafe compose service")
        for v in service["volumes"]:
            target = v["target"]
            require(v["type"] == "bind" and Path(v["source"]).resolve() == expected[name].pop(target)
                    and v.get("read_only", False) == (target != "/out"), "mount mismatch")
        require(not expected[name], "missing mount")
    created = False
    try:
        docker(*compose, "create", "--no-build", "--pull", "never", env=env, timeout=35)
        created = True
    finally:
        report = discover(folder, project)
        ids = {n: s["id"] for n, s in report["containers"].items()}
        if not created or report["errors"] or any(s["status"] != "created" for s in report["containers"].values()):
            shutdown(folder, project, ids)
            if created:
                raise ValueError("incomplete provisioning")
    manifest = dict(request, containers=ids, network=report["network"])
    write(folder/"manifest.json", manifest)
    return manifest


def execute(folder, manifest):
    ids, project = manifest["containers"], manifest["project"]
    full = manifest["profile"] == "full"
    try:
        docker("start", ids["app"])
        deadline = time.monotonic()+(30 if full else 20)
        while True:
            app = inspect(project, "app", ids["app"])
            require(app["status"] == "running" and not app["restarts"] and not app["oom"], "receiver stopped")
            require(time.monotonic() < deadline, "readiness timeout")
            if app["health"] == "healthy" and (folder/"receiver/ledger.ndjson").is_file():
                break
            time.sleep(0.5)
        ready = time.time_ns()//1_000_000
        require(20000 <= manifest["epochMs"]-ready <= 130000, "insufficient setup window")
        write(folder/"ready.json", dict(atMs=ready, receiver=app))
        docker("start", ids["k6"])
        require(docker("wait", ids["k6"], timeout=1680 if full else 220) == "0", "k6 failed")
        if full:
            # Relative k6 timers can finish slightly before the wall-clock deadline.
            remaining = manifest["epochMs"]/1000 + 1500 - time.time()
            require(remaining <= 1, "premature k6 exit")
            if remaining > 0:
                time.sleep(remaining)
        app = inspect(project, "app", ids["app"])
        write(folder/"pre-stop.json", dict(atMs=time.time_ns()//1_000_000, receiver=app))
        require(app["status"] == "running" and app["health"] == "healthy" and not app["restarts"]
                and not app["oom"], "receiver lost readiness")
    finally:
        stopped = shutdown(folder, project, ids)
    require(stopped, "incomplete shutdown")


def run(full=False):
    if full:
        import full_check
    project = ("vc4f-" if full else "vc4s-") + uuid.uuid4().hex
    require(BASE.resolve() == BASE, "redirected evidence root")
    folder = BASE/project
    folder.mkdir(parents=True, exist_ok=False)
    print(folder, flush=True)
    valid = False
    stage = "prepare"
    try:
        manifest = prepare(folder, project, full=True) if full else prepare(folder, project)
        stage = "execute"
        execute(folder, manifest)
        stage = "check"
        write(folder/"result.json", full_check.check(folder) if full else check(folder))
        valid = True
    except Exception as exc:
        # Only controlled validation strings are safe to retain.
        reason = str(exc) if type(exc) is ValueError else type(exc).__name__
        write(folder/"failure.json", dict(stage=stage, reason=reason))
        print("FAIL", stage, reason)
    finally:
        hashes = {p.relative_to(folder).as_posix(): digest(p) for p in folder.rglob("*") if p.is_file()}
        write(folder/"receipt.json", dict(valid=valid, hashes=hashes))
    return 0 if valid else 1


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--approved-short", action="store_true")
    mode.add_argument("--approved-full", action="store_true")
    raise SystemExit(run(parser.parse_args().approved_full))

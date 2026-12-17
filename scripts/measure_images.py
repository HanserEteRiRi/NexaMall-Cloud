"""Measure local images in an isolated Compose project. No generated config on disk."""
from datetime import datetime
import json
import os
from pathlib import Path
import secrets
import subprocess
import time

ROOT = Path(__file__).resolve().parents[1]
SERVICES = ("inventory", "channel", "payment", "trade")


def run(*args, data=None, env=None):
    return subprocess.run(args, input=data, env=env, cwd=ROOT, check=True, timeout=240,
                          stdout=subprocess.PIPE, encoding="utf-8", errors="replace").stdout.strip()


def inspect_json(kind, name):
    return json.loads(run("docker", kind, "inspect", name))[0]


def timestamp(value):
    return datetime.fromisoformat(value.replace("Z", "+00:00"))


def measure(name, cid, image_id):
    marker = "local-checkpoint=submitted" if name == "trade" else name + "-listener"
    deadline = time.monotonic() + 90
    while time.monotonic() < deadline:
        logs = run("docker", "logs", "--timestamps", cid)
        ready = next((line.split()[0] for line in logs.splitlines() if marker in line), None)
        if ready:
            break
        if not inspect_json("container", cid)["State"]["Running"]:
            raise RuntimeError(f"{name} exited before {marker}: {logs[-1800:]}")
        time.sleep(1)
    else:
        raise TimeoutError(f"{name} did not reach {marker}")

    container = inspect_json("container", cid)
    if container["Image"] != image_id or container["Mounts"]:
        raise RuntimeError(f"{name} image mismatch or unexpected mounts")
    state = container["State"]
    processes = run("docker", "top", cid, "-eo", "pid,uid,comm").splitlines()
    if [str(state["Pid"]), "10001", "java"] not in [line.split() for line in processes]:
        raise RuntimeError(f"{name} expected Java PID 1 as UID 10001, got {processes}")
    memory = run("docker", "stats", "--no-stream", "--format", "{{.MemUsage}}", cid)
    seconds = (timestamp(ready) - timestamp(state["StartedAt"])).total_seconds()
    return dict(image_id=image_id, marker=marker, startup_seconds=seconds,
                memory_usage_limit=memory, pid1="java", uid=10001, mounts=[])


def main():
    project = "nexamall-metrics-" + secrets.token_hex(8)
    tag = os.getenv("NEXAMALL_TAG") or run("git", "rev-parse", "HEAD")
    env = dict(os.environ, NEXAMALL_TAG=tag)
    for prefix in ("M3_STOCK", "M3_TRADE", "M5_CHANNEL", "M5_PAYMENT"):
        env[prefix + "_PASSWORD"] = secrets.token_hex(24)
    base = ["docker", "compose", "-p", project, "-f", "compose.m3.yaml",
            "-f", "compose.m4.yaml", "-f", "compose.m5.yaml"]
    config = json.loads(run(*base, "config", "--format", "json", env=env))
    services = config["services"]
    images = {}
    for name in SERVICES:
        image = f"nexamall/{name}:{tag}"
        images[name] = inspect_json("image", image)["Id"]
        service = services[name]
        args = (service.get("entrypoint") or [])[3:] + (service.get("command") or [])
        if name == "trade":
            args.extend(["--trade.action=submit", "--trade.pause=submitted", "--trade.buyer=7",
                         "--trade.key=metrics", "--trade.items=1:87:1,1:88:2,2:87:1"])
        service.pop("entrypoint", None)
        service.pop("volumes", None)
        service.update(image=image, command=args)

    def compose(*args):
        return run("docker", "compose", "-p", project, "-f", "-", *args, data=json.dumps(config), env=env)

    results, ids = {}, {}
    try:
        compose("up", "-d", "--wait", *(name + "-db" for name in SERVICES))
        for name in SERVICES:
            if name == "trade":
                compose("exec", "-T", "inventory-db", "psql", "-U", "inventory_app", "-d", "inventory",
                        "-c", "INSERT INTO inventory VALUES (1,87,10,0),(1,88,5,0),(2,87,2,0)")
            compose("up", "-d", "--no-deps", "--pull", "never", name)
            ids[name] = compose("ps", "-aq", name)
            results[name] = measure(name, ids[name], images[name])
        run("docker", "stop", "-t", "20", *ids.values())
        for name, cid in ids.items():
            state = inspect_json("container", cid)["State"]
            if state["Status"] != "exited" or state["ExitCode"] != 143:
                raise RuntimeError(f"{name} unexpected SIGTERM result {state}")
            results[name]["sigterm_exit"] = state["ExitCode"]
    finally:
        compose("down", "--volumes", "--timeout", "10")

    report = ROOT / "target/image-runtime.json"
    report.parent.mkdir(exist_ok=True)
    output = json.dumps(dict(tag=tag, services=results), indent=2)
    report.write_text(output + "\n", encoding="utf-8")
    print(output)


if __name__ == "__main__":
    main()

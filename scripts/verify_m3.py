"""Run the packaged services in a disposable, isolated Compose project."""
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import time

ROOT = Path(__file__).resolve().parents[1]
PROJECT = "nexamall-m3-" + secrets.token_hex(8)
ENV = dict(os.environ, M3_STOCK_PASSWORD=secrets.token_hex(24), M3_TRADE_PASSWORD=secrets.token_hex(24))


IMAGES = ROOT / "target/images"
ENV["NEXAMALL_TAG"] = json.loads((IMAGES / "inventory.json").read_text())["revision"]
FILES = ["-f", "compose.m3.yaml"]


def compose(*args, data=None):
    result = subprocess.run(["docker", "compose", *FILES, "-p", PROJECT, *args],
                            cwd=ROOT, env=ENV, input=data, stdout=subprocess.PIPE, encoding="utf-8",
                            errors="replace", timeout=300)
    if result.returncode:
        print(result.stdout)
        result.check_returncode()
    return result.stdout.strip()


def sql(service, query):
    return compose("exec", "-T", service + "-db", "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
                   "-U", service + "_app", "-d", service, "-c", query)


def check(actual, expected):
    if actual != expected:
        raise RuntimeError(f"Expected {expected!r}, got {actual!r}")


def submit(key, items, expected):
    output = compose("run", "--rm", "-T", "--no-deps", "trade", "--trade.action=submit",
                     "--trade.buyer=7", "--trade.key=" + key, "--trade.items=" + items)
    match = re.search(r"trade-result trace=([0-9a-f-]+) purchase=([0-9a-f-]+) result=(\w+)", output)
    if not match:
        raise RuntimeError(output)
    trace, purchase, phase = match.groups()
    check(phase, expected)
    print(f"M3 Compose trace={trace} purchase={purchase} result={phase}", flush=True)
    return trace, purchase


def start(*services):
    config = json.loads(compose("config", "--format", "json"))["services"]
    expected = {}
    for name in ("inventory", "trade", "payment", "channel"):
        if name not in config:
            continue
        image = json.loads((IMAGES / f"{name}.json").read_text())
        check(image["revision"], ENV["NEXAMALL_TAG"])
        check(config[name]["image"], image["name"])
        check(bool(config[name].get("volumes")), False)
        check(bool(config[name].get("build")), False)
        check(subprocess.check_output(["docker", "image", "inspect", "--format", "{{.Id}}",
                                      image["name"]], text=True).strip(), image["id"])
        expected[name] = image["id"]
    compose("up", "-d", "--wait", "inventory", "trade-db", *services)
    # A detached one-shot probe also exposes the actual CLI container for inspection.
    probe = compose("run", "-d", "--no-deps", "-T", "trade", "--trade.action=due").splitlines()[-1]
    for name, image_id in expected.items():
        cid = probe if name == "trade" else compose("ps", "-q", name)
        data = json.loads(subprocess.check_output(["docker", "inspect", cid]))[0]
        check(data["Config"]["Labels"]["com.docker.compose.project"], PROJECT)
        check(data["Image"], image_id)
        check(data["Mounts"], [])
        print(f"Image {name} id={image_id} mounts=0", flush=True)
    check(subprocess.check_output(["docker", "wait", probe], text=True, timeout=90).strip(), "0")
    subprocess.run(["docker", "rm", probe], check=True)
    for _ in range(60):
        if "inventory-listener" in compose("logs", "inventory"):
            break
        time.sleep(1)
    else:
        raise RuntimeError(compose("logs", "inventory"))



def verify():
    start()
    sql("inventory", "INSERT INTO inventory VALUES (1,87,10,0),(1,88,5,0),(2,87,1,0),(3,87,9,0)")
    items = "1:87:1,1:88:2,2:87:1"
    trace, purchase = submit("success", items, "AWAITING_PAYMENT")
    replay, same = submit("success", items, "AWAITING_PAYMENT")
    check(same, purchase)
    check(trace != replay, True)
    failed, _ = submit("shortage", items, "SHORTAGE")
    logs = compose("logs", "inventory")
    check(f"trace={trace} method=Reserve" in logs, True)
    check(f"trace={failed} method=Release" in logs, True)
    check(sql("trade", "SELECT phase,total,expires_at IS NOT NULL FROM trade.purchase ORDER BY phase"),
          "AWAITING_PAYMENT|19500|t\nSHORTAGE|19500|f")
    check(sql("trade", "SELECT count(*) FROM trade.shop_order"), "4")
    check(sql("trade", "SELECT count(DISTINCT reservation_id) FROM trade.line"), "6")
    check(sql("inventory", "SELECT available,reserved FROM inventory ORDER BY shop_id,sku_id"),
          "9|1\n3|2\n0|1\n9|0")
    check(sql("inventory", "SELECT status,count(*) FROM inventory_reservation GROUP BY status ORDER BY status"),
          "REJECTED|1\nRELEASED|2\nRESERVED|3")
    print("M3 Compose verified two purchases, four shop orders, six lines and inventory balances")


if __name__ == "__main__":
    try:
        verify()
    finally:
        compose("down", "--volumes", "--timeout", "10")

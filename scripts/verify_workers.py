"""Exercise both Kafka paths with resident workers in a disposable M5 project."""
from contextlib import contextmanager
import json
import re
import secrets
import sys
import time

sys.dont_write_bytecode = True
from verify_m5 import BASKET, channel, env, stock, trade
from verify_m4 import TOPIC, docker, kafka
from verify_m3 import check, compose, sql, submit

RESULTS = "payment.results.v1"


def start():
    env.PROJECT = "nexamall-workers-" + secrets.token_hex(8)
    env.start("kafka", "payment", "channel")
    for service in ("payment", "channel"):
        for _ in range(60):
            if service + "-listener" in compose("logs", service):
                break
            time.sleep(1)
        else:
            raise RuntimeError(compose("logs", service))
    for topic in (TOPIC, RESULTS):
        kafka("topics", "--create", "--topic", topic, "--partitions", "3", "--replication-factor", "1")
    sql("inventory", "INSERT INTO inventory VALUES (1,87,10,0),(1,88,5,0),(2,87,2,0),(3,87,9,0)")


def checkout():
    _, purchase = submit("paid", BASKET, "AWAITING_PAYMENT")
    result = trade("pay", "--trade.payment-key=first")
    match = re.search(r"attempt=([0-9a-f-]+) status=PENDING", result)
    if not match:
        raise RuntimeError(result)
    attempt = match.group(1)
    channel("paid", attempt)
    channel("notify", attempt)
    check(sql("channel", "SELECT purchase_id,amount,currency,status FROM channel.payment_attempt"),
          f"{purchase}|19500|JPY|PAID")
    check(sql("payment", "SELECT purchase_id,amount,currency,status FROM payment.orders"),
          f"{purchase}|19500|JPY|PAID")
    return purchase, attempt


@contextmanager
def worker(service, tasks=None, pause=None, extra=(), lease_seconds=8):
    args = [f"--{service}.role=worker", f"--{service}.worker.lease-seconds={lease_seconds}"]
    if tasks:
        args.append(f"--{service}.worker.tasks={tasks}")
    if pause:
        args.append(f"--{service}.pause={pause}")
    args.extend(extra)
    # Override the entire service command, including payment's API mode.
    cid = compose("run", "-d", "-T", "--no-deps", service, *args).splitlines()[-1]
    data = json.loads(docker("inspect", cid))[0]
    labels = data["Config"]["Labels"]
    check(labels["com.docker.compose.project"], env.PROJECT)
    check(labels["com.docker.compose.service"], service)
    check(labels["com.docker.compose.oneoff"].lower(), "true")
    cid = data["Id"]  # Only target this immutable container ID, never a reused name.
    try:
        check(data["Config"]["Cmd"], args)
        check(data["Image"], json.loads((env.IMAGES / f"{service}.json").read_text())["id"])
        check(data["Mounts"], [])
        print(f"worker={cid[:12]} service={service} tasks={tasks} pause={pause}", flush=True)
        yield cid
    except Exception:
        print(docker("logs", "--tail", "80", cid), flush=True)
        raise
    finally:
        if docker("inspect", "--format", "{{.State.Running}}", cid) == "true":
            docker("stop", "--timeout", "15", cid)
        docker("rm", cid)


def await_log(cid, marker, count=1):
    deadline = time.monotonic() + 100
    while time.monotonic() < deadline:
        logs = docker("logs", cid)
        if logs.count(marker) >= count:
            return logs
        if docker("inspect", "--format", "{{.State.Running}}", cid) != "true":
            break
        time.sleep(0.4)
    raise RuntimeError(f"{cid[:12]} missing {count} occurrences of {marker}")


def interrupt(cid, point):
    logs = await_log(cid, "local-checkpoint=" + point)
    docker("kill", "--signal=KILL", cid)
    check(docker("wait", cid), "137")
    print(f"killed={cid[:12]} checkpoint={point} exit=137", flush=True)
    return logs


def replay(service):
    if service == "trade":
        task = "publish"
        state = """SELECT event_id,generation,state='DONE' FROM trade.outbox
                   JOIN trade.work USING(purchase_id) WHERE kind='PUBLISH'"""
        ack = "publish-ack"
    else:
        task = None
        state = "SELECT event_id,generation,sent_at IS NOT NULL FROM payment.outbox"
        ack = "payment-ack"
    event = sql(service, f"SELECT event_id FROM {service}.outbox")
    check(bool(event), True)
    with worker(service, task, "ack") as first:
        before = interrupt(first, "ack")
        check(any(ack in line and event in line for line in before.splitlines()), True)
        check(sql(service, state), f"{event}|1|f")
    with worker(service, task) as replacement:
        check(first != replacement, True)
        after = await_log(replacement, ack)
        check(any(ack in line and event in line for line in after.splitlines()), True)
        for _ in range(30):
            if sql(service, state) == f"{event}|2|t":
                break
            time.sleep(0.5)
        check(sql(service, state), f"{event}|2|t")
    print(f"{service} event={event} generation=1->2 sent=true", flush=True)
    return event


def check_offsets(topic, group):
    # Both records share the original purchase key. Empty partitions may have no commit.
    ends = kafka("get-offsets", "--topic", topic, "--time", "-1")
    offsets = {int(part): int(end) for name, part, end in
               (line.split(":") for line in ends.splitlines() if line.startswith(topic + ":"))}
    check(set(offsets), {0, 1, 2})
    check(sorted(offsets.values()), [0, 0, 2])
    for _ in range(5):
        report = kafka("consumer-groups", "--describe", "--group", group)
        rows = [line.split() for line in report.splitlines() if line.split()[:2] == [group, topic]]
        committed = {int(row[2]): int(row[3]) for row in rows if row[3] != "-"}
        if all(committed.get(p, 0) == end for p, end in offsets.items()):
            print(f"{group} end={offsets} committed={committed} lag=0", flush=True)
            return
        time.sleep(1)
    raise RuntimeError(report)


def recover_consumer(topic, event, purchase, attempt):
    if topic == TOPIC:
        task, point, marker, group = "notice", "inbox", "notice-result=", "payment-notice-v1"
        inbox = "trade.inbox"
        effect = "SELECT purchase_id,event_id,sequence_no FROM trade.notice"
        expected = f"{purchase}|{event}|1"
    else:
        task, point, marker, group = "results", "payment-inbox", "payment-inbox=", "trade-payment-results-v1"
        inbox = "trade.payment_inbox"
        effect = "SELECT id,phase,paid_attempt_id,total FROM trade.purchase"
        expected = f"{purchase}|PAID|{attempt}|19500"

    def verify_effect():
        check(sql("trade", f"SELECT purchase_id,event_id FROM {inbox}"), f"{purchase}|{event}")
        check(sql("trade", effect), expected)

    with worker("trade", task, point) as first:
        before = interrupt(first, point)
        check(before.count(marker + "APPLIED"), 1)
        verify_effect()
    with worker("trade", task) as replacement:
        check(first != replacement, True)
        # Offset zero must be re-read after the crash, followed by the duplicate at one.
        after = await_log(replacement, marker + "DUPLICATE", 2)
        duplicates = [line for line in after.splitlines() if marker + "DUPLICATE" in line]
        check([line.split("offset=")[-1].split()[0] for line in duplicates], ["0", "1"])
        check(after.count(marker + "APPLIED"), 0)
        check_offsets(topic, group)
        verify_effect()
    print(f"{topic} effect={expected} applied=1 duplicates=2", flush=True)


def verify():
    start()
    purchase, attempt = checkout()
    for service, topic in (("trade", TOPIC), ("payment", RESULTS)):
        event = replay(service)
        recover_consumer(topic, event, purchase, attempt)
    check(sql("trade", "SELECT count(*) FROM trade.line WHERE state='CONFIRMING'"), "3")
    stock(["9|1", "3|2", "1|1", "9|0"])
    print(f"C.3 purchase={purchase} paid=19500 reserved=4 checkpoints=4", flush=True)


if __name__ == "__main__":
    try:
        verify()
    finally:
        compose("down", "--volumes", "--timeout", "10")

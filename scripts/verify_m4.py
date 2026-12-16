"""Verify Kafka delivery and the notice projection with isolated service processes."""
import secrets
import subprocess
import sys
import time
import uuid

sys.dont_write_bytecode = True
import verify_m3 as env
from verify_m3 import check, compose, sql, submit

env.FILES.extend(["-f", "compose.m4.yaml"])
TOPIC = "trade.awaiting-payment.v1"
BROKER = ("--bootstrap-server", "kafka:9092")


def kafka(tool, *args, data=None):
    return compose("exec", "-T", "kafka", f"/opt/kafka/bin/kafka-{tool}.sh", *BROKER, *args, data=data)


def worker(action, count=1):
    output = compose("run", "--rm", "-T", "--no-deps", "trade", "--trade.action=" + action,
                     "--trade.count=" + str(count))
    results = [line for line in output.splitlines() if any(marker in line for marker in
               ("publish-ack", "published event=", "notice-result=", "work-register", "work-empty"))]
    print("\n".join(results), flush=True)
    return output


def send(key, *payloads):
    kafka("console-producer", "--topic", TOPIC, "--property", "parse.key=true",
          "--property", "key.separator=:", data="".join(f"{key}:{payload}\n" for payload in payloads))


def verify_order():
    _, purchase = submit("order", "1:87:1,2:87:1", "AWAITING_PAYMENT")
    # A second sequence is a local ordering fixture, never a second business transition.
    extra_id = uuid.UUID(int=((time.time_ns() // 1_000_000) << 80) | (7 << 76)
                         | (2 << 62) | secrets.randbits(62))
    second = f"{extra_id}|{purchase}|2|AWAITING_PAYMENT|2026-12-16T00:00:00Z"
    send(purchase, second, "invalid")
    check("applied=1" in worker("publish"), True)
    check(sql("trade", "SELECT state FROM trade.work WHERE kind='PUBLISH'"), "DONE")
    messages = worker("consume", 3)
    for result in ("GAP", "INVALID", "APPLIED"):
        check("notice-result=" + result in messages, True)
    first = sql("trade", "SELECT payload FROM trade.inbox")
    check(first.split("|")[0], sql("trade", "SELECT event_id FROM trade.outbox"))
    check(sql("trade", "SELECT sequence_no FROM trade.notice"), "1")
    # Replay the isolated original bytes with the original key, then redeliver both versions.
    replay = sql("trade", "SELECT payload FROM trade.isolated WHERE reason='GAP'")
    check(replay, second)
    send(purchase, replay, first, replay)
    results = worker("consume", 3)
    check(results.count("notice-result=DUPLICATE"), 2)
    check(sql("trade", "SELECT count(*) FROM trade.inbox"), "2")
    check(sql("trade", "SELECT event_id,sequence_no FROM trade.notice"), f"{extra_id}|2")
    check(sql("trade", "SELECT reason,resolved_at IS NOT NULL FROM trade.isolated ORDER BY reason"),
          "GAP|t\nINVALID|f")
    print("M4.4 verified ordered replay, two duplicates and isolated malformed message", flush=True)


def docker(*args):
    return subprocess.check_output(["docker", *args], cwd=env.ROOT, stderr=subprocess.STDOUT,
                                   encoding="utf-8", errors="replace", timeout=30).strip()


def interrupt(point, action, *args, service="trade"):
    name = f"{env.PROJECT}-{point}"
    compose("run", "-d", "--no-deps", "-T", "--name", name, service, f"--{service}.action={action}",
            f"--{service}.pause={point}", *args)
    owner = docker("inspect", "--format", '{{index .Config.Labels "com.docker.compose.project"}}', name)
    check(owner, env.PROJECT)
    try:
        deadline = time.monotonic() + 100
        while time.monotonic() < deadline:
            logs = docker("logs", name)
            if "local-checkpoint=" + point in logs:
                docker("kill", "--signal=KILL", name)
                check(docker("wait", name), "137")
                stage = "M5.6" if env.PROJECT.startswith("nexamall-m5-") else "M4.5"
                print(f"{stage} killed={point} exit=137", flush=True)
                return logs
            if docker("inspect", "--format", "{{.State.Running}}", name) != "true":
                break
            time.sleep(0.3)
        raise RuntimeError(logs)
    finally:
        docker("rm", "-f", name)


def lag():
    ends = kafka("get-offsets", "--topic", TOPIC, "--time", "-1")
    offsets = {int(partition): int(end) for topic, partition, end in
               (line.split(":") for line in ends.splitlines() if line.startswith(TOPIC + ":"))}
    check(set(offsets), {0, 1, 2})
    report = kafka("consumer-groups", "--describe", "--group", "payment-notice-v1")
    rows = [line.split() for line in report.splitlines() if line.split()[:2] == ["payment-notice-v1", TOPIC]]
    committed = {int(row[2]): int(row[3]) for row in rows if row[1] == TOPIC and row[3] != "-"}
    # Inactive groups may omit uncommitted partitions. The fresh test topic starts at offset 0.
    print(f"M4.5 end={offsets} committed={committed}", flush=True)
    return sum(end - committed.get(partition, 0) for partition, end in offsets.items())


def verify_crashes():
    items = "1:87:1,2:87:1"
    interrupt("submitted", "submit", "--trade.buyer=7", "--trade.key=before", "--trade.items=" + items)
    purchase = sql("trade", "SELECT id FROM trade.purchase WHERE submit_key='before' AND phase='AWAITING_PAYMENT'")
    event = sql("trade", f"SELECT event_id FROM trade.outbox WHERE purchase_id='{purchase}'")
    check(bool(event), True)
    check(sql("trade", f"SELECT state,generation FROM trade.work WHERE purchase_id='{purchase}' AND kind='PUBLISH'"),
          "READY|0")
    check(submit("before", items, "AWAITING_PAYMENT")[1], purchase)
    submit("backlog", items, "AWAITING_PAYMENT")
    pending = "SELECT count(*) FROM trade.work WHERE kind='PUBLISH' AND state<>'DONE'"
    check(sql("trade", pending), "2")

    ack = interrupt("ack", "publish")
    check(f"event={event} generation=1" in ack, True)
    check(sql("trade", pending), "2")
    check(sql("trade", f"SELECT state,generation FROM trade.work WHERE purchase_id='{purchase}' AND kind='PUBLISH'"),
          "LEASED|1")
    # Expire just the interrupted fixture, leaving the worker's real generation check in place.
    sql("trade", f"""UPDATE trade.work SET lease_until=now()-interval '1 second'
                     WHERE purchase_id='{purchase}' AND kind='PUBLISH' AND generation=1""")
    start = time.monotonic()
    retry = worker("publish", 2)
    send_time = time.monotonic() - start
    check(f"event={event} generation=2" in retry, True)
    check(sql("trade", pending), "0")
    check(lag(), 3)
    check(sql("trade", "SELECT sum(generation-1) FROM trade.work WHERE kind='PUBLISH'"), "1")
    max_delay = sql("trade", """SELECT round(max(extract(epoch FROM (w.completed_at-o.created_at)))*1000)
                                FROM trade.outbox o JOIN trade.work w USING(purchase_id) WHERE w.kind='PUBLISH'""")

    # A failed projection must also roll back the inbox insert and leave the offset unchanged.
    sql("trade", "ALTER TABLE trade.notice ADD CONSTRAINT reject_notice CHECK (false) NOT VALID")
    try:
        try:
            worker("consume")
        except subprocess.CalledProcessError as error:
            check("reject_notice" in error.stdout, True)
        else:
            raise RuntimeError("Expected notice write to fail")
    finally:
        sql("trade", "ALTER TABLE trade.notice DROP CONSTRAINT reject_notice")
    check(sql("trade", "SELECT count(*) FROM trade.inbox"), "2")
    check(lag(), 3)
    received = interrupt("inbox", "consume")
    check("notice-result=APPLIED" in received, True)
    check(sql("trade", "SELECT count(*) FROM trade.inbox"), "3")
    check(lag(), 3)
    start = time.monotonic()
    recovery = worker("consume", 3)
    consume_time = time.monotonic() - start
    check(recovery.count("notice-result=DUPLICATE"), 2)
    check(recovery.count("notice-result=APPLIED"), 1)
    check(lag(), 0)
    check(sql("trade", """SELECT count(*) FROM trade.outbox o JOIN trade.inbox i USING(event_id,purchase_id)
                           WHERE i.responsibility='payment-notice'"""), "3")
    check(sql("trade", "SELECT count(*) FROM trade.notice"), "3")
    check(sql("trade", "SELECT count(*) FROM trade.inbox"), "4")
    print(f"M4.5 publish_pending=2->0 lag=3->0 retries=1 max_delivery_ms={max_delay} "
          f"publish_recovery_s={send_time:.3f} consume_recovery_s={consume_time:.3f}", flush=True)

    sql("trade", f"""UPDATE trade.purchase SET expires_at=now()-interval '1 second' WHERE id='{purchase}';
                     UPDATE trade.work SET due_at=(SELECT expires_at FROM trade.purchase WHERE id='{purchase}')
                       WHERE kind='DUE' AND purchase_id='{purchase}'""")
    check("applied=1" in worker("due"), True)
    check("work-empty" in worker("due"), True)
    check(sql("trade", "SELECT purchase_id,status FROM trade.payment_review"), f"{purchase}|PENDING_CHECK")
    check(sql("trade", "SELECT count(*) FROM trade.purchase WHERE phase='AWAITING_PAYMENT'"), "3")
    check(sql("inventory", "SELECT status,count(*) FROM inventory_reservation GROUP BY status"), "RESERVED|6")
    check(sql("inventory", "SELECT available,reserved FROM inventory ORDER BY shop_id").splitlines(),
          ["7|3", "7|3", "9|0"])
    print("M4.5 verified pending=1 awaiting=3 reserved=6 unaffected=9/0", flush=True)


def verify():
    env.start("kafka")
    kafka("topics", "--create", "--topic", TOPIC, "--partitions", "3", "--replication-factor", "1")
    sql("inventory", "INSERT INTO inventory VALUES (1,87,10,0),(2,87,10,0),(3,87,9,0)")
    verify_order()
    verify_crashes()


if __name__ == "__main__":
    try:
        verify()
    finally:
        compose("down", "--volumes", "--timeout", "10")

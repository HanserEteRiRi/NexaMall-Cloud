"""Verify Kafka delivery and the notice projection with isolated service processes."""
import secrets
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


def verify():
    env.start("kafka")
    kafka("topics", "--create", "--topic", TOPIC, "--partitions", "3", "--replication-factor", "1")
    sql("inventory", "INSERT INTO inventory VALUES (1,87,10,0),(2,87,10,0),(3,87,9,0)")
    verify_order()


if __name__ == "__main__":
    try:
        verify()
    finally:
        compose("down", "--volumes", "--timeout", "10")

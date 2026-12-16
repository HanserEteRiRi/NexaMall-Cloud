"""Real local payment, simulator, inventory, trade and Kafka processes on private networks."""
import re
import secrets
import sys
import time

sys.dont_write_bytecode = True
from verify_m4 import env, kafka, interrupt
from verify_m3 import check, compose, sql, submit

env.FILES.extend(["-f", "compose.m5.yaml"])
env.PROJECT = "nexamall-m5-" + secrets.token_hex(8)
env.ENV.update(M5_CHANNEL_PASSWORD=secrets.token_hex(24), M5_PAYMENT_PASSWORD=secrets.token_hex(24))
BASKET = "1:87:1,1:88:2,2:87:1"
BUYER = ("--trade.buyer=7", "--trade.key=paid")


def run(service, action, *args):
    return compose("run", "--rm", "-T", "--no-deps", service, f"--{service}.action={action}", *args)


def trade(action, *args):
    return run("trade", action, *BUYER, *args)


def publish():
    run("payment", "publish", "--payment.count=10")
    check(sql("payment", "SELECT count(*) FROM payment.outbox WHERE sent_at IS NULL"), "0")


def channel(action, attempt):
    logs = run("channel", action, "--channel.attempt=" + attempt)
    check("channel-result status=PAID" in logs, True)


def stock(expected):
    check(sql("inventory", "SELECT available,reserved FROM inventory ORDER BY shop_id,sku_id").splitlines(), expected)


def paid_checkout():
    _, purchase = submit("paid", BASKET, "AWAITING_PAYMENT")
    result = trade("pay", "--trade.payment-key=first")
    attempt = re.search(r"attempt=([0-9a-f-]+) status=PENDING", result)
    if not attempt:
        raise RuntimeError(result)
    attempt = attempt.group(1)
    channel("paid", attempt)
    check(sql("payment", "SELECT count(*) FROM payment.outbox"), "0")
    channel("notify", attempt)
    check(sql("channel", "SELECT purchase_id,amount,currency,status FROM channel.payment_attempt"),
          f"{purchase}|19500|JPY|PAID")
    check(sql("payment", "SELECT purchase_id,amount,currency,status FROM payment.orders"), f"{purchase}|19500|JPY|PAID")
    publish()
    interrupt("payment-inbox", "consume-results")
    check(sql("trade", "SELECT phase,paid_attempt_id,expires_at IS NOT NULL FROM trade.purchase"), f"PAID|{attempt}|t")
    check(sql("trade", "SELECT count(*) FROM trade.payment_inbox"), "1")
    check("payment-inbox=DUPLICATE" in trade("consume-results"), True)
    interrupt("confirmed", "advance", *BUYER)
    check(sql("inventory", "SELECT count(*) FROM inventory_reservation WHERE status='CONFIRMED'"), "1")
    check(sql("trade", "SELECT count(*) FROM trade.shop_order WHERE fulfillment='READY'"), "0")
    trade("advance")
    check(sql("trade", "SELECT count(*) FROM trade.line WHERE state='CONFIRMED'"), "3")
    check(sql("trade", "SELECT total,fulfillment FROM trade.shop_order ORDER BY shop_id").splitlines(),
          ["12000|READY", "7500|READY"])
    stock(["9|0", "3|0", "1|0", "9|0"])
    print(f"M5.3 purchase={purchase} attempt={attempt} paid=19500 confirmed=3 ready=2", flush=True)


def verify():
    env.start("kafka", "payment", "channel")
    for service in ("payment", "channel"):
        for _ in range(60):
            if service + "-listener" in compose("logs", service):
                break
            time.sleep(1)
        else:
            raise RuntimeError(compose("logs", service))
    kafka("topics", "--create", "--topic", "payment.results.v1", "--partitions", "3", "--replication-factor", "1")
    sql("inventory", "INSERT INTO inventory VALUES (1,87,10,0),(1,88,5,0),(2,87,2,0),(3,87,9,0)")
    paid_checkout()


if __name__ == "__main__":
    try:
        verify()
    finally:
        compose("down", "--volumes", "--timeout", "10")

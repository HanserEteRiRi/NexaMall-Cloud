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


def expired_checkout():
    before = sql("inventory", "SELECT available,reserved FROM inventory ORDER BY shop_id,sku_id")
    _, purchase = submit("expired", BASKET, "AWAITING_PAYMENT")
    args = ("--trade.buyer=7", "--trade.key=expired")
    sql("trade", f"""UPDATE trade.purchase SET expires_at=now()-interval '1 second' WHERE id='{purchase}';
                     UPDATE trade.work SET due_at=(SELECT expires_at FROM trade.purchase WHERE id='{purchase}')
                       WHERE purchase_id='{purchase}' AND kind='DUE'""")
    check("applied=1" in run("trade", "due"), True)
    for attempt in range(1, 4):
        run("trade", "check-due", *args, "--trade.payment.port=1")
        state = "REVIEW" if attempt == 3 else "PENDING_CHECK"
        check(sql("trade", f"SELECT attempts,status FROM trade.payment_review WHERE purchase_id='{purchase}'"),
              f"{attempt}|{state}")
        if attempt < 3:
            sql("trade", f"UPDATE trade.payment_review SET retry_at=now() WHERE purchase_id='{purchase}'")
    check(sql("trade", f"""SELECT retry_at>now()+interval '4 minutes' FROM trade.payment_review
                            WHERE purchase_id='{purchase}'"""), "t")
    check(sql("trade", f"SELECT phase FROM trade.purchase WHERE id='{purchase}'"), "AWAITING_PAYMENT")
    check(sql("inventory", "SELECT count(*) FROM inventory_reservation WHERE status='RESERVED'"), "3")
    sql("trade", f"UPDATE trade.payment_review SET retry_at=now() WHERE purchase_id='{purchase}'")
    check("outcome=CLOSED" in run("trade", "check-due", *args), True)
    check(sql("channel", f"SELECT status FROM channel.payment_attempt WHERE purchase_id='{purchase}'"), "CLOSED")
    check(sql("inventory", "SELECT count(*) FROM inventory_reservation WHERE status='RESERVED'"), "3")
    publish()
    run("trade", "consume-results")
    run("trade", "advance", *args)
    check(sql("trade", f"SELECT phase,expires_at IS NOT NULL FROM trade.purchase WHERE id='{purchase}'"), "CLOSED|t")
    check(sql("trade", f"SELECT status FROM trade.payment_review WHERE purchase_id='{purchase}'"), "RESOLVED")
    check(sql("inventory", "SELECT available,reserved FROM inventory ORDER BY shop_id,sku_id"), before)
    print(f"M5.4 purchase={purchase} unresolved=3 retained=3 resolved=CLOSED released=3", flush=True)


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
    if "--expiry-only" not in sys.argv:
        paid_checkout()
    expired_checkout()


if __name__ == "__main__":
    try:
        verify()
    finally:
        compose("down", "--volumes", "--timeout", "10")

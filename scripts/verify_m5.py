"""Real local payment, simulator, inventory, trade and Kafka processes on private networks."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import redirect_stdout
import io
import re
import secrets
import subprocess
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
    if "--early-refund" in sys.argv:
        return
    trade("advance")
    check(sql("trade", "SELECT count(*) FROM trade.line WHERE state='CONFIRMED'"), "3")
    check(sql("trade", "SELECT total,fulfillment FROM trade.shop_order ORDER BY shop_id").splitlines(),
          ["12000|READY", "7500|READY"])
    stock(["9|0", "3|0", "1|0", "9|0"])
    print(f"M5.3 purchase={purchase} attempt={attempt} paid=19500 confirmed=3 ready=2", flush=True)


def request_refund(shop):
    result = trade("refund", f"--trade.shop={shop}", f"--trade.refund-key=return-{shop}")
    match = re.search(r"refund-result refund=([0-9a-f-]+) status=PENDING", result)
    if not match:
        raise RuntimeError(result)
    return match.group(1)


def refund_b():
    args = ("--trade.shop=2", "--trade.refund-key=return-2")
    with ThreadPoolExecutor(max_workers=2) as pool:
        refund, duplicate = pool.map(request_refund, [2, 2])
    check(duplicate, refund)
    check(sql("trade", "SELECT fulfillment FROM trade.shop_order WHERE shop_id=2"), "REFUNDING")
    check("channel-result status=REFUNDED" in run("channel", "refunded", "--channel.attempt=" + refund), True)
    # Deliberately omit the notification. No stock or credit should be freed on speculation.
    check(sql("payment", "SELECT refund_pending,refunded FROM payment.orders"), "7500|0")
    check(sql("trade", "SELECT status FROM trade.refund"), "PENDING")
    check("status=REFUNDED" in trade("query-refund", *args), True)
    interrupt("ack", "publish", service="payment")
    event = sql("payment", "SELECT event_id FROM payment.outbox WHERE sent_at IS NULL AND generation=1")
    check(bool(event), True)
    sql("payment", "UPDATE payment.outbox SET lease_until=now() WHERE sent_at IS NULL")
    publish()
    check(sql("payment", "SELECT event_id FROM payment.outbox WHERE generation=2"), event)
    logs = trade("consume-results", "--trade.count=2")
    check(logs.count("payment-inbox=APPLIED"), 1)
    check(logs.count("payment-inbox=DUPLICATE"), 1)
    check(sql("trade", "SELECT count(*) FROM trade.payment_inbox"), "2")
    check(sql("trade", "SELECT refund_id,shop_id,amount,status FROM trade.refund"), f"{refund}|2|7500|REFUNDED")
    check(sql("trade", "SELECT state FROM trade.refund_line"), "PENDING")
    check(sql("inventory", "SELECT count(*) FROM inventory_restock"), "0")
    early = "--early-refund" in sys.argv
    if early:
        check(sql("trade", "SELECT count(*) FROM trade.line WHERE state='CONFIRMING'"), "3")
    else:
        # Only this one command has a broken inventory endpoint.
        output = io.StringIO()
        try:
            with redirect_stdout(output):
                trade("advance", "--trade.inventory.port=1")
        except subprocess.CalledProcessError:
            if "method=Restock" not in output.getvalue() or "UNAVAILABLE" not in output.getvalue():
                raise RuntimeError(output.getvalue())
        else:
            raise RuntimeError("Expected unreachable inventory")
        check(sql("trade", "SELECT state FROM trade.refund_line"), "PENDING")
        check(sql("inventory", "SELECT count(*) FROM inventory_restock"), "0")
        print("M5.6 Restock=UNAVAILABLE pending=1 restocked=0", flush=True)
    interrupt("restocked", "advance", *BUYER)
    stock(["9|0", "3|0", "2|0", "9|0"])
    check(sql("trade", "SELECT state FROM trade.refund_line"), "PENDING")
    trade("advance")
    check("status=REFUNDED" in trade("refund", *args), True)
    check(sql("trade", "SELECT phase FROM trade.purchase"), "PAID")
    check(sql("trade", "SELECT total,fulfillment FROM trade.shop_order ORDER BY shop_id").splitlines(),
          ["12000|READY", "7500|REFUNDED"])
    check(sql("trade", "SELECT count(*) FROM trade.line WHERE state='CONFIRMED'"), "3")
    line = sql("trade", "SELECT refund_line_id,reservation_id,quantity FROM trade.refund_line WHERE state='RESTOCKED'")
    check(sql("inventory", "SELECT refund_line_id,reservation_id,quantity FROM inventory_restock"), line)
    check(sql("inventory", "SELECT count(*) FROM inventory_reservation WHERE status='CONFIRMED'"), "3")
    check(sql("payment", "SELECT sku_id,quantity,subtotal FROM payment.refund_lines"), "87|1|7500")
    check(sql("payment", "SELECT amount,refund_pending,refunded FROM payment.orders"), "19500|0|7500")
    check(sql("payment", "SELECT amount,refund_pending,refunded FROM payment.shop_limits ORDER BY shop_id").splitlines(),
          ["12000|0|0", "7500|0|7500"])
    check(sql("payment", "SELECT status FROM payment.attempts"), "PAID")
    check(sql("payment", "SELECT count(*) FROM payment.outbox WHERE event_type='REFUNDED'"), "1")
    check(sql("channel", "SELECT refund_id,shop_id,amount,status FROM channel.refunds"), f"{refund}|2|7500|REFUNDED")
    check(sql("channel", """SELECT (SELECT sum(amount) FROM channel.payment_attempt WHERE status='PAID')
                                - (SELECT sum(amount) FROM channel.refunds WHERE status='REFUNDED')"""), "12000")
    stock(["9|0", "3|0", "2|0", "9|0"])
    print(f"M5.5 refund={refund} early={early} restocked={line} net=12000 A=READY B=REFUNDED", flush=True)


def both_shops():
    with ThreadPoolExecutor(max_workers=2) as pool:
        a, b = pool.map(request_refund, [1, 2])
        check(a != b, True)
        check(sql("payment", "SELECT refund_pending,refunded FROM payment.orders"), "19500|0")
        check(sql("trade", "SELECT count(*) FROM trade.shop_order WHERE fulfillment='REFUNDING'"), "2")
        for action in ("refunded", "refund-notify"):
            for result in pool.map(lambda key: run("channel", action, "--channel.attempt=" + key), [a, b]):
                check("channel-result status=REFUNDED" in result, True)
    publish()
    check(trade("consume-results", "--trade.count=2").count("payment-inbox=APPLIED"), 2)
    check(sql("trade", "SELECT count(*) FROM trade.refund_line WHERE state='PENDING'"), "3")
    check(sql("trade", "SELECT count(*) FROM trade.line WHERE state='CONFIRMING'"), "3")
    check(sql("inventory", "SELECT count(*) FROM inventory_restock"), "0")
    interrupt("restocked", "advance", *BUYER)
    check(sql("inventory", "SELECT count(*) FROM inventory_restock"), "1")
    trade("advance")
    check(sql("trade", "SELECT count(*) FROM trade.shop_order WHERE fulfillment='REFUNDED'"), "2")
    check(sql("trade", "SELECT count(*) FROM trade.refund_line WHERE state='RESTOCKED'"), "3")
    check(sql("inventory", "SELECT count(*),sum(quantity) FROM inventory_restock"), "3|4")
    check(sql("inventory", "SELECT count(*) FROM inventory_reservation WHERE status='CONFIRMED'"), "3")
    check(sql("payment", "SELECT status,amount,refund_pending,refunded FROM payment.orders"), "PAID|19500|0|19500")
    check(sql("channel", "SELECT count(*),sum(amount) FROM channel.refunds WHERE status='REFUNDED'"), "2|19500")
    stock(["10|0", "5|0", "2|0", "9|0"])
    check(sql("channel", "SELECT count(*),sum(amount) FROM channel.payment_attempt WHERE status='PAID'"), "1|19500")
    print(f"M5.6 both={a},{b} early=True refunded=19500 lines=3 units=4 net=0", flush=True)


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
        if "--both" in sys.argv and "--early-refund" in sys.argv:
            both_shops()
        else:
            refund_b()
    if "--refund-only" not in sys.argv and "--early-refund" not in sys.argv:
        expired_checkout()


if __name__ == "__main__":
    try:
        verify()
    finally:
        compose("down", "--volumes", "--timeout", "10")

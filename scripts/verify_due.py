"""Verify automatic expiry and lost refund notifications in an isolated Compose project."""
from contextlib import ExitStack, contextmanager
import re
import sys
import time

sys.dont_write_bytecode = True
from verify_workers import start, worker
from verify_m5 import BASKET, channel, request_refund, run, stock
from verify_m3 import check, compose, sql


def wait_for(query, expected, timeout=100):
    deadline = time.monotonic() + timeout
    while True:
        result = sql("trade", query)
        if result == expected:
            return
        if time.monotonic() >= deadline:
            raise RuntimeError(f"{query}: expected {expected!r}, got {result!r}")
        time.sleep(1)


@contextmanager
def channel_timeout():
    # Only freeze this project's simulator RPC listener. Independent channel decisions
    # still go through its regular CLI, without sending a notification to payment.
    compose("pause", "channel")
    try:
        yield
    finally:
        compose("unpause", "channel")


def open_attempt(key):
    buyer = ("--trade.buyer=7", "--trade.key=" + key)
    result = run("trade", "submit", *buyer, "--trade.items=" + BASKET, "--trade.expiry-seconds=30")
    if "result=AWAITING_PAYMENT" not in result:
        raise RuntimeError(result)
    result = run("trade", "pay", *buyer, "--trade.payment-key=pay-" + key)
    match = re.search(r"payment-result purchase=([0-9a-f-]+) attempt=([0-9a-f-]+) status=PENDING", result)
    if not match:
        raise RuntimeError(result)
    return match.groups()


def verify_expiry(paid, closed, workers):
    purchase, attempt = paid
    other, late = closed
    with channel_timeout():
        workers.enter_context(worker("trade", "due,check,refund,results,resume",
                                     extra=("--trade.worker.review-seconds=5",)))
        wait_for("""SELECT count(*) FROM trade.payment_review
                    WHERE last_result='UNKNOWN' AND status='REVIEW' AND attempts>=3""", "2")
        check(sql("payment", "SELECT count(*) FROM payment.orders WHERE status='CLOSING'"), "2")
        check(sql("trade", """SELECT count(*) FROM trade.purchase
                              WHERE phase='AWAITING_PAYMENT' AND expires_at<=now()"""), "2")
        check(sql("inventory", "SELECT count(*) FROM inventory_reservation WHERE status='RESERVED'"), "6")
        stock(["8|2", "1|4", "0|2", "9|0"])
        channel("paid", attempt)
        check(sql("payment", "SELECT count(*) FROM payment.outbox"), "0")
        print(f"C.4 timeout REVIEW=2 reserved=8 payment during closure={attempt} notice omitted", flush=True)

    wait_for(f"SELECT phase,paid_attempt_id FROM trade.purchase WHERE id='{purchase}'", f"PAID|{attempt}")
    wait_for(f"SELECT phase,closed_attempt_id FROM trade.purchase WHERE id='{other}'", f"CLOSED|{late}")
    wait_for("SELECT count(*) FROM trade.shop_order WHERE fulfillment='READY'", "2")
    wait_for("""SELECT count(*) FROM trade.payment_review
                WHERE status='RESOLVED' AND attempts>=4 AND retry_at IS NULL""", "2")
    attempts = sql("trade", "SELECT purchase_id,attempts FROM trade.payment_review ORDER BY purchase_id")
    check("channel-result status=CLOSED" in run("channel", "paid", "--channel.attempt=" + late), True)
    for _ in range(2):
        channel("notify", attempt)
    check(sql("channel", "SELECT purchase_id,status,amount FROM channel.payment_attempt ORDER BY status"),
          f"{other}|CLOSED|19500\n{purchase}|PAID|19500")
    check(sql("inventory", "SELECT status,count(*) FROM inventory_reservation GROUP BY status ORDER BY status"),
          "CONFIRMED|3\nRELEASED|3")
    stock(["9|0", "3|0", "1|0", "9|0"])
    print(f"C.4 paid={purchase} closed={other} late=CLOSED duplicate notices=2", flush=True)
    return attempts


def verify_refund(purchase):
    refund = request_refund(2)
    with channel_timeout():
        wait_for("SELECT refund_id,status,check_result FROM trade.refund", f"{refund}|PENDING|UNKNOWN")
        check(sql("payment", "SELECT refund_pending,refunded FROM payment.orders WHERE status='PAID'"), "7500|0")
        check(sql("payment", f"""SELECT refund_pending,refunded FROM payment.shop_limits
                                 WHERE shop_id=2 AND purchase_id='{purchase}'"""), "7500|0")
        check(sql("inventory", "SELECT count(*) FROM inventory_restock"), "0")
        stock(["9|0", "3|0", "1|0", "9|0"])
        check("channel-result status=REFUNDED" in run("channel", "refunded", "--channel.attempt=" + refund), True)
        print(f"C.4 refund={refund} unknown pending=7500 restocked=0 notice omitted", flush=True)

    wait_for("SELECT refund_id,state,sku_id,quantity FROM trade.refund_line", f"{refund}|RESTOCKED|87|1")
    check(sql("trade", """SELECT check_state,check_result,check_after IS NULL,check_generation>=2
                           FROM trade.refund"""), "RESOLVED|REFUNDED|t|t")
    check(sql("trade", f"SELECT total,fulfillment FROM trade.shop_order WHERE purchase_id='{purchase}' ORDER BY shop_id"),
          "12000|READY\n7500|REFUNDED")
    check(sql("channel", "SELECT refund_id,amount,status FROM channel.refunds"), f"{refund}|7500|REFUNDED")
    check(sql("payment", "SELECT refund_id,amount,status FROM payment.refunds"), f"{refund}|7500|REFUNDED")
    check(sql("payment", "SELECT amount,refund_pending,refunded FROM payment.orders WHERE status='PAID'"), "19500|0|7500")
    check(sql("payment", "SELECT event_type FROM payment.outbox ORDER BY event_type"), "CLOSED\nPAID\nREFUNDED")
    check(sql("trade", "SELECT count(*) FROM trade.payment_inbox"), "3")
    check(sql("inventory", "SELECT count(*),sum(quantity) FROM inventory_restock"), "1|1")
    stock(["9|0", "3|0", "2|0", "9|0"])
    print(f"C.4 refund={refund} refunded=7500 pending=0 net=12000 restocked=1", flush=True)


def verify():
    start()
    paid = open_attempt("paid")
    closed = open_attempt("closed")
    with worker("payment"), ExitStack() as workers:
        attempts = verify_expiry(paid, closed, workers)
        verify_refund(paid[0])
        check(sql("trade", "SELECT purchase_id,attempts FROM trade.payment_review ORDER BY purchase_id"), attempts)


if __name__ == "__main__":
    try:
        verify()
    finally:
        compose("down", "--volumes", "--timeout", "10")

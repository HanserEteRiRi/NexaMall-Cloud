"""Verify automatic recovery when both shops refund before the first stock confirmation."""
import sys
import time

sys.dont_write_bytecode = True
from verify_workers import await_log, checkout, interrupt, start, worker
from verify_due import wait_for
from verify_m5 import request_refund, run, stock
from verify_m3 import check, compose, sql


def check_held():
    check(sql("trade", "SELECT count(*) FROM trade.line WHERE state='CONFIRMING'"), "3")
    check(sql("trade", "SELECT count(*),sum(quantity) FROM trade.refund_line WHERE state='PENDING'"), "3|4")
    check(sql("inventory", "SELECT count(*) FROM inventory_reservation WHERE status='RESERVED'"), "3")
    check(sql("inventory", "SELECT count(*) FROM inventory_restock"), "0")
    stock(["9|1", "3|2", "1|1", "9|0"])


def refund_both():
    # The results and refund loops run continuously. No stock recovery loop yet.
    wait_for("SELECT phase FROM trade.purchase", "PAID")
    refunds = [request_refund(shop) for shop in (1, 2)]
    check(len(set(refunds)), 2)
    for refund in refunds:
        check("channel-result status=REFUNDED" in run("channel", "refunded", "--channel.attempt=" + refund), True)
    wait_for("SELECT count(*) FROM trade.refund WHERE status='REFUNDED' AND check_state='RESOLVED'", "2")
    check(sql("trade", "SELECT count(*) FROM trade.payment_inbox"), "3")
    check_held()
    print(f"C.5 early refunds={refunds} held=4 confirmed=0 notices omitted", flush=True)


def recover():
    with worker("trade", "resume", "recovery-claimed") as first:
        await_log(first, "local-checkpoint=recovery-claimed")
        owner, generation, until = sql("trade", """SELECT recovery_owner,recovery_generation,
                                       floor(extract(epoch FROM recovery_until)*1000)::bigint
                                       FROM trade.purchase""").split("|")
        check(bool(owner), True)
        check(generation, "1")
        compose("pause", "inventory")
        paused = True
        try:
            interrupt(first, "recovery-claimed")
            killed = time.monotonic()
            print(f"fault={time.time():.3f} owner={owner} generation=1 inventory=paused", flush=True)
            with worker("trade", "resume") as second:
                check(first != second, True)
                logs = await_log(second, "recovery-claim owner=")
                successor = logs.split("recovery-claim owner=", 1)[1].split()[0]
                check(successor != owner, True)
                claimed = int(logs.split("claimed_ms=", 1)[1].split()[0])
                check(claimed >= int(until), True)
                print(f"successor={successor} lease_until_ms={until} claimed_ms={claimed} "
                      f"claim_after={time.monotonic()-killed:.2f}s", flush=True)
                wait_for("""SELECT recovery_failures>=3 AND recovery_after>clock_timestamp()
                            AND recovery_owner IS NULL FROM trade.purchase""", "t")
                retries = sql("trade", """SELECT recovery_generation,recovery_failures,
                                         recovery_after FROM trade.purchase""")
                check_held()
                print(f"inventory unavailable generation|failures|retry_at={retries}", flush=True)
                compose("unpause", "inventory")
                paused = False
                wait_for("SELECT count(*) FROM trade.refund_line WHERE state='RESTOCKED'", "3")
                wait_for("""SELECT recovery_generation>=5 AND recovery_failures=0 AND recovery_owner IS NULL
                            FROM trade.purchase""", "t")
                await_log(second, "done=true applied=1")
                print(f"recovered_after={time.monotonic()-killed:.2f}s worker={second[:12]}", flush=True)
        finally:
            if paused:
                compose("unpause", "inventory")


def verify():
    start()
    purchase, _ = checkout()
    with worker("payment"), worker("trade", "results,refund", extra=("--trade.worker.review-seconds=5",)):
        refund_both()
        recover()
        expected = "1|12000|REFUNDED\n2|7500|REFUNDED"
        for name in ("channel", "payment"):
            check(sql(name, f"SELECT shop_id,amount,status FROM {name}.refunds ORDER BY shop_id"), expected)
        check(sql("trade", "SELECT shop_id,total,fulfillment FROM trade.shop_order ORDER BY shop_id"), expected)
        check(sql("payment", "SELECT amount,refund_pending,refunded FROM payment.orders"), "19500|0|19500")
        check(sql("trade", "SELECT count(*) FROM trade.line WHERE state='CONFIRMED'"), "3")
        check(sql("inventory", "SELECT count(*) FROM inventory_reservation WHERE status='CONFIRMED'"), "3")
        lines = "SELECT refund_line_id,reservation_id,quantity FROM {} ORDER BY refund_line_id"
        check(sql("inventory", lines.format("inventory_restock")), sql("trade", lines.format("trade.refund_line")))
        check(sql("inventory", "SELECT count(*),sum(quantity) FROM inventory_restock"), "3|4")
        stock(["10|0", "5|0", "2|0", "9|0"])
        print(f"C.5 purchase={purchase} paid=19500 refunded=19500 net=0 lines=3 units=4 stock=10/0,5/0,2/0,9/0",
              flush=True)


if __name__ == "__main__":
    try:
        verify()
    finally:
        compose("down", "--volumes", "--timeout", "10")

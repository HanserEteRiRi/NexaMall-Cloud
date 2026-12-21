"""Crash after inventory commits, then observe recovery by a different resident worker."""
from dataclasses import dataclass
import re
import sys

sys.dont_write_bytecode = True
from verify_due import wait_for
from verify_workers import await_log, checkout, interrupt, start, worker
from verify_m5 import request_refund, run, stock
from verify_m4 import docker
from verify_m3 import check, compose, sql


@dataclass(frozen=True)
class Crash:
    point: str
    container: str
    owner: str
    generation: int
    until_ms: int
    killed_ms: int


def claim(logs, purchase, generation):
    pattern = (rf"recovery-claim owner=(\S+) lease=Lease\[id={purchase}, generation={generation}\] "
               r"claimed_ms=(\d+)")
    matches = re.findall(pattern, logs)
    check(len(matches), 1)
    owner, claimed = matches[0]
    return owner, int(claimed)


def crash(cid, purchase, point):
    snapshot = sql("trade", """
        SELECT recovery_owner,recovery_generation,
               floor(extract(epoch FROM recovery_until)*1000),
               floor(extract(epoch FROM clock_timestamp())*1000)
        FROM trade.purchase WHERE recovery_until>clock_timestamp()""")
    owner, generation, until, observed = snapshot.split("|")
    logs = interrupt(cid, point)
    killed = int(sql("trade", "SELECT floor(extract(epoch FROM clock_timestamp())*1000)"))
    recorded, claimed = claim(logs, purchase, int(generation))
    check(recorded, owner)
    check(claimed <= int(observed) <= killed < int(until), True)
    print(f"C.5 {point} container={cid[:12]} owner={owner} generation={generation} claimed_ms={claimed} "
          f"pre_kill_ms={observed} post_kill_ms={killed} expires_ms={until} remaining_ms={int(until)-killed}",
          flush=True)
    return Crash(point, cid, owner, int(generation), int(until), killed)


def takeover(cid, purchase, previous):
    generation = previous.generation + 1
    logs = await_log(cid, "done=true applied=1")
    owner, claimed = claim(logs, purchase, generation)
    check(cid != previous.container and owner != previous.owner, True)
    check(claimed >= previous.until_ms, True)
    check(f"recovery-finish owner={owner} lease=Lease[id={purchase}, generation={generation}] "
          "done=true applied=1" in logs, True)
    row = sql("trade", """
        SELECT recovery_generation,floor(extract(epoch FROM recovery_after)*1000)
        FROM trade.purchase WHERE recovery_until IS NULL AND recovery_owner IS NULL AND recovery_failures=0""")
    current, finished = map(int, row.split("|"))
    check(current, generation)
    check(finished >= claimed, True)
    print(f"C.5 takeover={previous.point} container={cid[:12]} owner={owner} generation={current} "
          f"claimed_ms={claimed} after_expiry_ms={claimed-previous.until_ms} finished_ms={finished} "
          f"recovery_ms={finished-previous.killed_ms}", flush=True)
    return owner


def restock_record():
    return sql("inventory", """
        SELECT r.refund_line_id,r.reservation_id,i.shop_id,i.sku_id,r.quantity
        FROM inventory_restock r JOIN inventory_reservation i USING(reservation_id)""")


def verify_final(purchase, attempt, refund, record):
    check(sql("trade", "SELECT id,phase,paid_attempt_id,total FROM trade.purchase"),
          f"{purchase}|PAID|{attempt}|19500")
    check(sql("trade", "SELECT total,fulfillment FROM trade.shop_order ORDER BY shop_id"),
          "12000|READY\n7500|REFUNDED")
    check(sql("trade", "SELECT refund_id,shop_id,amount,status FROM trade.refund"), f"{refund}|2|7500|REFUNDED")
    check(sql("trade", "SELECT count(*) FROM trade.payment_inbox"), "2")
    check(sql("payment", "SELECT amount,refund_pending,refunded FROM payment.orders"), "19500|0|7500")
    check(sql("payment", "SELECT amount,refund_pending,refunded FROM payment.shop_limits ORDER BY shop_id"),
          "12000|0|0\n7500|0|7500")
    check(sql("channel", "SELECT attempt_id,amount,status FROM channel.payment_attempt"), f"{attempt}|19500|PAID")
    check(sql("channel", "SELECT refund_id,shop_id,amount,status FROM channel.refunds"), f"{refund}|2|7500|REFUNDED")
    check(sql("inventory", "SELECT count(*) FROM inventory_reservation WHERE status='CONFIRMED'"), "3")
    check(restock_record(), record)
    stock(["9|0", "3|0", "2|0", "9|0"])
    print(f"C.5 purchase={purchase} paid=19500 refund={refund} refunded=7500 net=12000 "
          f"A=READY B=REFUNDED restock={record} stock=9/0,3/0,2/0,9/0", flush=True)


def verify():
    start()
    with worker("payment"), worker("trade", "results,refund"):
        purchase, attempt = checkout()
        with worker("trade", "resume", "confirmed") as first:
            await_log(first, "local-checkpoint=confirmed")
            check(sql("inventory", "SELECT count(*) FROM inventory_reservation WHERE status='CONFIRMED'"), "1")
            check(sql("trade", "SELECT count(*) FROM trade.line WHERE state='CONFIRMING'"), "3")
            confirmed = crash(first, purchase, "confirmed")

        with worker("trade", "resume", "restocked", lease_seconds=15) as second:
            wait_for("SELECT count(*) FROM trade.shop_order WHERE fulfillment='READY'", "2")
            second_owner = takeover(second, purchase, confirmed)
            check(sql("trade", "SELECT count(*) FROM trade.line WHERE state='CONFIRMED'"), "3")
            stock(["9|0", "3|0", "1|0", "9|0"])
            refund = request_refund(2)
            check("channel-result status=REFUNDED" in run("channel", "refunded", "--channel.attempt=" + refund), True)
            await_log(second, "local-checkpoint=restocked")
            with worker("trade", "resume") as standby:
                record = restock_record()
                check(record.endswith("|2|87|1") and "\n" not in record, True)
                line = """SELECT d.refund_line_id,d.reservation_id,r.shop_id,d.sku_id,d.quantity,d.state
                          FROM trade.refund_line d JOIN trade.refund r USING(refund_id)"""
                check(sql("trade", line), record + "|PENDING")
                stock(["9|0", "3|0", "2|0", "9|0"])
                await_log(standby, "trade-worker-listener")
                check("recovery-claim" not in docker("logs", standby), True)
                print(f"C.5 standby={standby[:12]} active before kill, inventory={record} trade=PENDING", flush=True)
                restocked = crash(second, purchase, "restocked")
                check(restocked.owner, second_owner)
                check(restocked.generation, confirmed.generation + 2)
                wait_for(line, record + "|RESTOCKED")
                takeover(standby, purchase, restocked)
                verify_final(purchase, attempt, refund, record)


if __name__ == "__main__":
    try:
        verify()
    finally:
        compose("down", "--volumes", "--timeout", "10")

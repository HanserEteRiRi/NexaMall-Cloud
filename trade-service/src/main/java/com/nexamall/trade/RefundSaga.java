package com.nexamall.trade;

import java.util.UUID;

import com.nexamall.inventory.v1.RestockReply;
import com.nexamall.payment.v1.Operation;
import com.nexamall.payment.v1.Outcome;
import com.nexamall.payment.v1.PaymentsGrpc;
import com.nexamall.payment.v1.Status;
import com.nexamall.telemetry.Signals;
import io.grpc.StatusRuntimeException;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@Profile("local")
record RefundSaga(JdbcTemplate db, TransactionTemplate tx, TradeMapper trades,
                  InventoryClient inventory, LocalCheckpoint checkpoint) {
    private record Shop(long buyer, UUID attempt, long amount, String currency, String fulfillment) {}
    private record Item(UUID reservation, long sku, int quantity, long subtotal) {}
    private record Restock(UUID lineId, TradeMapper.Line original, UUID refundId) {}

    Outcome request(UUID purchaseId, long shopId, String refundKey, boolean query,
                    PaymentsGrpc.PaymentsBlockingStub rpc) {
        var saved = tx.execute(status -> claim(purchaseId, shopId, refundKey, query));
        if (saved.getStatus() != Status.PENDING) return saved;
        var command = saved.getOperation();
        try {
            var reply = query ? rpc.queryRefund(command) : rpc.refund(command);
            // Only the inbox changes the local decision, even for a synchronous success.
            return reply.getOperation().equals(command) ? reply : saved.toBuilder().setStatus(Status.CONFLICT).build();
        } catch (StatusRuntimeException unavailable) {
            return saved.toBuilder().setStatus(Status.UNKNOWN).build();
        }
    }

    private static Outcome result(Status status) {
        return Outcome.newBuilder().setStatus(status).build();
    }

    private Outcome claim(UUID id, long shopId, String key, boolean query) {
        if (key.isBlank() || !"PAID".equals(trades.lock(id))) return result(Status.CONFLICT);
        var shop = db.query("""
                SELECT p.buyer_id,p.paid_attempt_id,s.total,p.currency,s.fulfillment
                FROM trade.purchase p JOIN trade.shop_order s ON s.purchase_id=p.id
                WHERE p.id=? AND s.shop_id=? FOR UPDATE OF s
                """, (rs, n) -> new Shop(rs.getLong(1), rs.getObject(2, UUID.class), rs.getLong(3),
                        rs.getString(4), rs.getString(5)), id, shopId).stream().findFirst().orElse(null);
        if (shop == null) return result(Status.CONFLICT);
        var prior = db.query("""
                SELECT purchase_id,attempt_id,shop_id,amount,currency,refund_id,status
                FROM trade.refund WHERE buyer_id=? AND refund_key=?
                """, (rs, n) -> Outcome.newBuilder().setStatus(Status.valueOf(rs.getString(7)))
                .setOperation(Operation.newBuilder().setPurchaseId(rs.getString(1)).setAttemptId(rs.getString(2))
                        .setShopId(rs.getLong(3)).setAmount(rs.getLong(4)).setCurrency(rs.getString(5))
                        .setRefundId(rs.getString(6))).build(), shop.buyer, key).stream().findFirst().orElse(null);
        if (prior != null) {
            var op = prior.getOperation();
            return op.getPurchaseId().equals(id.toString()) && op.getShopId() == shopId
                    ? prior : result(Status.CONFLICT);
        }
        if (query) return result(Status.NOT_FOUND);
        if (!shop.fulfillment.equals("READY") && !shop.fulfillment.equals("BLOCKED")) return result(Status.CONFLICT);
        var refund = Ids.v7();
        int inserted = db.update("""
                INSERT INTO trade.refund(refund_id,purchase_id,shop_id,buyer_id,refund_key,attempt_id,amount,currency)
                SELECT ?,?,?,?,?,?,?,? WHERE (SELECT COALESCE(sum(amount),0) FROM trade.refund
                    WHERE purchase_id=? AND status <> 'FAILED') + ? <= (SELECT total FROM trade.purchase WHERE id=?)
                ON CONFLICT DO NOTHING
                """, refund, id, shopId, shop.buyer, key, shop.attempt, shop.amount, shop.currency, id, shop.amount, id);
        if (inserted == 0) return result(Status.CONFLICT);
        var items = db.query("""
                SELECT reservation_id,sku_id,quantity,subtotal FROM trade.line WHERE purchase_id=? AND shop_id=?
                """, (rs, n) -> new Item(rs.getObject(1, UUID.class), rs.getLong(2), rs.getInt(3),
                        rs.getLong(4)), id, shopId);
        long remaining = shop.amount;
        for (var item : items) {
            remaining = Math.subtractExact(remaining, item.subtotal);
            db.update("""
                    INSERT INTO trade.refund_line(refund_line_id,refund_id,reservation_id,sku_id,quantity,subtotal)
                    VALUES (?,?,?,?,?,?)
                    """, Ids.v7(), refund, item.reservation, item.sku, item.quantity, item.subtotal);
        }
        if (remaining != 0) throw new IllegalStateException("Refund subtotal mismatch");
        db.update("UPDATE trade.shop_order SET fulfillment='REFUNDING' WHERE purchase_id=? AND shop_id=?", id, shopId);
        return Outcome.newBuilder().setStatus(Status.PENDING).setOperation(Operation.newBuilder()
                .setPurchaseId(id.toString()).setAttemptId(shop.attempt.toString()).setShopId(shopId)
                .setAmount(shop.amount).setCurrency(shop.currency).setRefundId(refund.toString())).build();
    }

    // Called under the same purchase lock as the payment inbox.
    String decision(UUID purchase, UUID attempt, UUID refund, Operation op) {
        return db.query("""
                SELECT status FROM trade.refund WHERE purchase_id=? AND attempt_id=? AND refund_id=?
                    AND shop_id=? AND amount=? AND currency=? FOR UPDATE
                """, (rs, n) -> rs.getString(1), purchase, attempt, refund, op.getShopId(), op.getAmount(),
                op.getCurrency()).stream().findFirst().orElse(null);
    }

    void finish(UUID purchase, UUID refund, long shop, Status decision) {
        db.update("""
                UPDATE trade.refund SET status=?,check_state='RESOLVED',check_after=NULL,check_result=?
                WHERE refund_id=?
                """, decision.name(), decision.name(), refund);
        if (decision == Status.FAILED) {
            db.update("UPDATE trade.refund_line SET state='FAILED' WHERE refund_id=?", refund);
        }
        int updated = db.update("""
                UPDATE trade.shop_order SET fulfillment=CASE
                    WHEN ? THEN 'REFUNDED'
                    WHEN EXISTS (SELECT FROM trade.line WHERE purchase_id=? AND state <> 'CONFIRMED') THEN 'BLOCKED'
                    ELSE 'READY' END
                WHERE purchase_id=? AND shop_id=? AND fulfillment='REFUNDING'
                """, decision == Status.REFUNDED, purchase, purchase, shop);
        if (updated != 1) throw new IllegalStateException("Refund lost its fulfillment hold");
    }

    void restock(UUID purchase, UUID trace, Runnable guard) {
        while (true) {
            var item = db.query("""
                    SELECT d.refund_line_id,d.reservation_id,r.shop_id,d.sku_id,d.quantity,r.refund_id
                    FROM trade.refund r JOIN trade.refund_line d USING (refund_id)
                    JOIN trade.line l ON l.reservation_id=d.reservation_id
                    WHERE r.purchase_id=? AND r.status='REFUNDED' AND d.state='PENDING'
                        AND l.state='CONFIRMED' AND l.purchase_id=r.purchase_id AND l.shop_id=r.shop_id
                        AND l.sku_id=d.sku_id AND l.quantity=d.quantity
                    ORDER BY r.shop_id,d.sku_id LIMIT 1
                    """, (rs, n) -> new Restock(rs.getObject(1, UUID.class), new TradeMapper.Line(
                            rs.getObject(2, UUID.class), rs.getLong(3), rs.getLong(4), rs.getInt(5), "CONFIRMED"),
                            rs.getObject(6, UUID.class)),
                    purchase).stream().findFirst().orElse(null);
            if (item == null) return;
            try (var s = Signals.open("trade.restock", purchase.toString())) {
                s.refund(item.refundId.toString());
                s.line(item.lineId.toString());
                if (guard instanceof Recovery.LeaseGuard lease) s.generation(lease.generation());
                restockLine(trace, guard, item, s);
            }
        }
    }

    private void restockLine(UUID trace, Runnable guard, Restock item, Signals s) {
        Signals.count("restock.request");
        s.log("restock.request");
        try {
            var result = inventory.restock(trace, item.lineId, item.original);
            if (result != RestockReply.Status.RESTOCKED) {
                throw new IllegalStateException("Restock " + item.lineId + " result=" + result);
            }
            Signals.count("restock.ack");
            s.log("restock.ack");
            checkpoint.reach("restocked");
            int changed = tx.execute(status -> {
                guard.run();
                return db.update("""
                        UPDATE trade.refund_line SET state='RESTOCKED' WHERE refund_line_id=? AND state='PENDING'
                        """, item.lineId);
            });
            // Only a committed PENDING -> RESTOCKED transition counts as local completion.
            String event = changed == 1 ? "restock.finished" : "restock.replay";
            Signals.count(event);
            s.log(event);
        } catch (RuntimeException failure) {
            s.failure("RESTOCK_INCOMPLETE");
            s.log("restock.incomplete");
            throw failure;
        }
    }
}

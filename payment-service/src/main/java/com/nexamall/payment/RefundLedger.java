package com.nexamall.payment;

import java.util.UUID;

import com.google.protobuf.InvalidProtocolBufferException;
import com.nexamall.payment.v1.Operation;
import com.nexamall.payment.v1.Outcome;
import com.nexamall.payment.v1.Shop;
import com.nexamall.payment.v1.Snapshot;
import com.nexamall.payment.v1.Status;
import com.nexamall.telemetry.Signals;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.nexamall.payment.v1.Status.*;

// Both claim and apply run in short local transactions, always locking the paid order first.
record RefundLedger(JdbcTemplate db) {
    Outcome claim(Operation op) {
        if (!validId(op.getRefundId()) || !op.getUnknownFields().asMap().isEmpty()) return result(op, CONFLICT);
        Snapshot snapshot = lockPaidOrder(op);
        if (snapshot == null) return result(op, CONFLICT);
        Outcome existing = find(op);
        if (existing.getStatus() != NOT_FOUND) return existing;

        Shop target = snapshot.getShopsList().stream().filter(s -> s.getShopId() == op.getShopId())
                .findFirst().orElse(null);
        if (target == null || target.getAmount() != op.getAmount()) return result(op, CONFLICT);
        for (Shop shop : snapshot.getShopsList()) {
            db.update("""
                    INSERT INTO payment.shop_limits (purchase_id,shop_id,amount) VALUES (?,?,?)
                    ON CONFLICT DO NOTHING
                    """, op.getPurchaseId(), shop.getShopId(), shop.getAmount());
        }
        UUID id = UUID.fromString(op.getRefundId());
        int inserted = db.update("""
                INSERT INTO payment.refunds (refund_id,purchase_id,attempt_id,shop_id,amount,currency)
                VALUES (?,?,?,?,?,?) ON CONFLICT DO NOTHING
                """, id, op.getPurchaseId(), UUID.fromString(op.getAttemptId()), op.getShopId(),
                target.getAmount(), snapshot.getCurrency());
        if (inserted == 0) return result(op, CONFLICT);

        adjust(op, target.getAmount(), 0);
        Signals.committed("refund_held");
        for (var line : target.getItemsList()) {
            db.update("""
                    INSERT INTO payment.refund_lines (refund_id,reservation_id,sku_id,quantity,subtotal)
                    VALUES (?,?,?,?,?)
                    """, id, line.getReservationId(), line.getSkuId(), line.getQuantity(), line.getSubtotal());
        }
        return result(op, UNKNOWN);
    }

    private Snapshot lockPaidOrder(Operation op) {
        var rows = db.queryForList("""
                SELECT o.snapshot FROM payment.orders o JOIN payment.attempts a
                  ON a.purchase_id=o.purchase_id AND a.attempt_id=o.current_attempt
                WHERE o.purchase_id=? AND o.current_attempt::text=? AND o.currency=?
                  AND o.status='PAID' AND a.status='PAID' FOR UPDATE OF o
                """, byte[].class, op.getPurchaseId(), op.getAttemptId(), op.getCurrency());
        if (rows.isEmpty()) return null;
        try {
            return Snapshot.parseFrom(rows.getFirst());
        } catch (InvalidProtocolBufferException invalid) {
            throw new IllegalStateException("Unreadable payment snapshot", invalid);
        }
    }

    Outcome find(Operation op) {
        if (!validId(op.getRefundId())) return result(op, CONFLICT);
        return db.query("""
                SELECT purchase_id,attempt_id,shop_id,amount,currency,status FROM payment.refunds WHERE refund_id=?
                """, (rs, index) -> {
            Operation saved = Operation.newBuilder().setPurchaseId(rs.getString("purchase_id"))
                    .setAttemptId(rs.getString("attempt_id")).setShopId(rs.getLong("shop_id"))
                    .setAmount(rs.getLong("amount")).setCurrency(rs.getString("currency"))
                    .setRefundId(op.getRefundId()).build();
            return result(op, saved.equals(op) ? Status.valueOf(rs.getString("status")) : CONFLICT);
        }, UUID.fromString(op.getRefundId())).stream().findFirst().orElse(result(op, NOT_FOUND));
    }

    Outcome apply(Outcome reply) {
        Operation op = reply.getOperation();
        if (lockPaidOrder(op) == null) return result(op, CONFLICT);
        Outcome saved = find(op);
        if (saved.getStatus() == NOT_FOUND) return result(op, CONFLICT);
        if (saved.getStatus() != UNKNOWN && saved.getStatus() != PENDING) return saved;

        Status status = reply.getStatus();
        if (status == CONFLICT) return reply;
        if (status != PENDING && status != FAILED && status != REFUNDED) return result(op, UNKNOWN);
        UUID id = UUID.fromString(op.getRefundId());
        db.update("UPDATE payment.refunds SET status=? WHERE refund_id=?", status.name(), id);
        if (status == PENDING) return reply;
        adjust(op, -op.getAmount(), status == REFUNDED ? op.getAmount() : 0);
        db.update("""
                INSERT INTO payment.outbox (event_id,purchase_id,attempt_id,event_type,amount,currency,refund_id,shop_id)
                VALUES (?,?,?,?,?,?,?,?)
                """, PaymentService.v7(), op.getPurchaseId(), UUID.fromString(op.getAttemptId()), status.name(),
                op.getAmount(), op.getCurrency(), id, op.getShopId());
        return reply;
    }

    private void adjust(Operation op, long pendingDelta, long refundedDelta) {
        // CHECK constraints enforce both caps and reject a double release.
        int orders = db.update("""
                UPDATE payment.orders SET refund_pending=refund_pending+?,refunded=refunded+? WHERE purchase_id=?
                """, pendingDelta, refundedDelta, op.getPurchaseId());
        int shops = db.update("""
                UPDATE payment.shop_limits SET refund_pending=refund_pending+?,refunded=refunded+?
                WHERE purchase_id=? AND shop_id=?
                """, pendingDelta, refundedDelta, op.getPurchaseId(), op.getShopId());
        if (orders != 1 || shops != 1) throw new IllegalStateException("Missing refund limit");
        if (pendingDelta < 0) Signals.committed(refundedDelta > 0 ? "refund_succeeded" : "refund_failed");
    }

    private static boolean validId(String value) {
        try {
            UUID id = UUID.fromString(value);
            return id.version() == 7 && id.variant() == 2 && id.toString().equals(value);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static Outcome result(Operation op, Status status) {
        return Outcome.newBuilder().setOperation(op).setStatus(status).build();
    }
}

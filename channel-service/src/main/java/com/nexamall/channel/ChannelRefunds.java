package com.nexamall.channel;

import java.util.Optional;
import java.util.UUID;

import com.nexamall.payment.v1.Operation;
import com.nexamall.payment.v1.Outcome;
import com.nexamall.payment.v1.Status;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@Profile("local")
class ChannelRefunds {
    private final JdbcClient db;
    private final TransactionTemplate transaction;

    ChannelRefunds(JdbcClient db, TransactionTemplate transaction) {
        this.db = db;
        this.transaction = transaction;
    }

    Optional<Outcome> find(String id) {
        return db.sql("""
                SELECT purchase_id, attempt_id, shop_id, amount, currency, status
                FROM channel.refunds WHERE refund_id = ?
                """).param(id).query((row, index) -> Outcome.newBuilder()
                .setOperation(Operation.newBuilder().setRefundId(id).setShopId(row.getLong("shop_id"))
                        .setPurchaseId(row.getString("purchase_id")).setAttemptId(row.getString("attempt_id"))
                        .setAmount(row.getLong("amount")).setCurrency(row.getString("currency")))
                .setStatus(Status.valueOf(row.getString("status"))).build()).optional();
    }

    private Status lookup(Operation op) {
        return find(op.getRefundId()).map(record -> record.getOperation().equals(op)
                ? record.getStatus() : Status.CONFLICT).orElse(Status.NOT_FOUND);
    }

    Outcome execute(Operation op, Status target) {
        Status status = Status.CONFLICT;
        if (validId(op.getRefundId()) && op.getShopId() > 0 && op.getAmount() > 0 && "JPY".equals(op.getCurrency())) {
            status = target == Status.UNKNOWN ? lookup(op) : transaction.execute(tx -> apply(op, target));
        }
        return Outcome.newBuilder().setOperation(op).setStatus(status).build();
    }

    private static boolean validId(String value) {
        try {
            UUID id = UUID.fromString(value);
            return id.version() == 7 && id.variant() == 2 && id.toString().equals(value);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private Status apply(Operation op, Status target) {
        // All shops serialize on the charge. Read occupied credit only after taking its lock.
        var paid = db.sql("""
                SELECT amount FROM channel.payment_attempt
                WHERE attempt_id = ? AND purchase_id = ? AND currency = ? AND status = 'PAID' FOR UPDATE
                """).params(op.getAttemptId(), op.getPurchaseId(), op.getCurrency()).query(Long.class).optional();
        if (paid.isEmpty()) return Status.CONFLICT;

        Status current = lookup(op);
        if (target == Status.PENDING && current == Status.NOT_FOUND) {
            int inserted = db.sql("""
                    INSERT INTO channel.refunds (refund_id, purchase_id, attempt_id, shop_id, amount, currency, status)
                    SELECT ?, ?, ?, ?, ?, ?, 'PENDING'
                    WHERE (SELECT coalesce(sum(amount), 0) FROM channel.refunds
                           WHERE attempt_id = ? AND status IN ('PENDING','REFUNDED')) <= ?
                    ON CONFLICT DO NOTHING
                    """).params(op.getRefundId(), op.getPurchaseId(), op.getAttemptId(), op.getShopId(),
                    op.getAmount(), op.getCurrency(), op.getAttemptId(), paid.get() - op.getAmount()).update();
            return inserted == 1 ? Status.PENDING : Status.CONFLICT;
        }
        if (current == Status.PENDING && (target == Status.REFUNDED || target == Status.FAILED)) {
            db.sql("""
                    UPDATE channel.refunds SET status = ?
                    WHERE refund_id = ? AND status = 'PENDING'
                    """).params(target.name(), op.getRefundId()).update();
            return lookup(op);
        }
        return current;
    }
}

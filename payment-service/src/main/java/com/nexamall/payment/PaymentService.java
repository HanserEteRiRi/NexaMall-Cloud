package com.nexamall.payment;

import java.util.Arrays;
import java.util.HashSet;
import java.util.UUID;
import java.util.function.Function;

import com.nexamall.payment.v1.AttemptKey;
import com.nexamall.payment.v1.ExpireRequest;
import com.nexamall.payment.v1.Operation;
import com.nexamall.payment.v1.Outcome;
import com.nexamall.payment.v1.Snapshot;
import com.nexamall.payment.v1.StartRequest;
import com.nexamall.payment.v1.Status;
import com.nexamall.telemetry.Signals;
import io.grpc.StatusRuntimeException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import static com.nexamall.payment.v1.Status.*;

final class PaymentService {
    private final PaymentChannel channel;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final RefundLedger refunds;

    PaymentService(PaymentChannel channel, JdbcTemplate db, TransactionTemplate tx) {
        this.channel = channel;
        this.db = db;
        this.tx = tx;
        this.refunds = new RefundLedger(db);
    }

    Outcome probe(Operation operation) {
        return channel.query(operation);
    }

    Outcome start(StartRequest request) {
        Snapshot snapshot = request.getSnapshot();
        if (request.getKey().isBlank() || !valid(snapshot)) return result(CONFLICT);
        Outcome attempt = tx.execute(transaction -> {
            var claim = claim(snapshot, request.getKey());
            if (claim.getStatus() == CONFLICT || claim.getStatus() == EXPIRED) transaction.setRollbackOnly();
            return claim;
        });
        // Never issue a new Open on an expired replay. An earlier Open could still be in flight.
        return invoke(attempt, snapshot.getExpiresMs() <= System.currentTimeMillis() ? channel::query : channel::open);
    }

    Outcome query(AttemptKey key) {
        return invoke(find(key.getPurchaseId(), key.getKey()), channel::query);
    }

    Outcome close(AttemptKey key) {
        return invoke(find(key.getPurchaseId(), key.getKey()), channel::close);
    }

    private void ensureOrder(Snapshot snapshot) {
        db.update("""
                INSERT INTO payment.orders (purchase_id,buyer_id,amount,currency,expires_ms,snapshot,origin_context)
                VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
                """, snapshot.getPurchaseId(), snapshot.getBuyerId(), snapshot.getAmount(), snapshot.getCurrency(),
                snapshot.getExpiresMs(), snapshot.toByteArray(), Signals.parent());
    }

    private String lockOrder(Snapshot snapshot) {
        return db.query("SELECT snapshot,status FROM payment.orders WHERE purchase_id=? FOR UPDATE",
                (rs, row) -> Arrays.equals(snapshot.toByteArray(), rs.getBytes(1)) ? rs.getString(2) : "CONFLICT",
                snapshot.getPurchaseId()).stream().findFirst().orElse("MISSING");
    }

    private Outcome claim(Snapshot snapshot, String key) {
        String purchase = snapshot.getPurchaseId();
        ensureOrder(snapshot);
        String state = lockOrder(snapshot);
        if ("CONFLICT".equals(state)) return result(CONFLICT);
        if ("CLOSING".equals(state) || "CLOSED".equals(state)) return result(EXPIRED);

        var replay = find(purchase, key);
        if (replay.hasOperation()) return replay;
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT FROM payment.attempts WHERE buyer_id=? AND request_key=?)
                """, Boolean.class, snapshot.getBuyerId(), key))) return result(CONFLICT);
        var current = find(purchase, "");
        if (current.getStatus() == PAID) return current;
        if (snapshot.getExpiresMs() <= System.currentTimeMillis()) return result(EXPIRED);
        if (unresolved(current)) return result(BUSY);

        return createAttempt(snapshot, key);
    }

    private Outcome createAttempt(Snapshot snapshot, String key) {
        String purchase = snapshot.getPurchaseId();
        UUID id = v7();
        int inserted = db.update("""
                INSERT INTO payment.attempts (attempt_id,purchase_id,buyer_id,request_key)
                VALUES (?,?,?,?) ON CONFLICT (buyer_id,request_key) DO NOTHING
                """, id, purchase, snapshot.getBuyerId(), key);
        if (inserted == 0) return result(CONFLICT);
        db.update("UPDATE payment.orders SET current_attempt=? WHERE purchase_id=?", id, purchase);
        return find(purchase, key);
    }

    Outcome expire(ExpireRequest request) {
        Snapshot snapshot = request.getSnapshot();
        if (!valid(snapshot)) return result(REVIEW);
        Outcome attempt = tx.execute(transaction -> beginClosure(snapshot, request.getLegacy()));
        if (!unresolved(attempt) || !attempt.hasOperation()) return attempt;

        // The order is fenced against Start. Do not hold its row lock across either RPC.
        Operation op = attempt.getOperation();
        try {
            Outcome reply = channel.query(op);
            if (!op.equals(reply.getOperation())) return result(REVIEW);
            switch (reply.getStatus()) {
                case PENDING, NOT_FOUND, FAILED -> reply = channel.close(op);
                case PAID, CLOSED -> { }
                case UNKNOWN -> { return reply; }
                default -> { return result(REVIEW); }
            }
            if (!op.equals(reply.getOperation())) return result(REVIEW);
            if (reply.getStatus() == UNKNOWN) return reply;
            return finishClosure(reply);
        } catch (StatusRuntimeException failure) {
            return attempt.toBuilder().setStatus(UNKNOWN).build();
        }
    }

    private Outcome beginClosure(Snapshot snapshot, boolean legacy) {
        boolean due = snapshot.getExpiresMs() <= System.currentTimeMillis();
        if (!legacy && due) ensureOrder(snapshot);
        String state = lockOrder(snapshot);
        if ("CONFLICT".equals(state) || ("MISSING".equals(state) && legacy)) return result(REVIEW);
        String purchase = snapshot.getPurchaseId();
        Outcome current = find(purchase, "");
        if ("PAID".equals(state)) return current;
        if ("CLOSED".equals(state)) return current.toBuilder().setStatus(CLOSED).build();
        if (!due) return result(PENDING);
        if (!current.hasOperation()) {
            if (legacy) return result(REVIEW);
            current = createAttempt(snapshot, "expire-" + v7());
            if (!current.hasOperation()) return result(REVIEW);
        }
        db.update("UPDATE payment.orders SET status='CLOSING' WHERE purchase_id=?", purchase);
        // Even a locally failed or cancelled attempt must be checked against the channel.
        return current.toBuilder().setStatus(UNKNOWN).build();
    }

    private Outcome finishClosure(Outcome reply) {
        return tx.execute(transaction -> {
            Operation op = reply.getOperation();
            String purchase = op.getPurchaseId();
            String state = db.queryForObject("SELECT status FROM payment.orders WHERE purchase_id=? FOR UPDATE",
                    String.class, purchase);
            Outcome current = find(purchase, "");
            if (!current.getOperation().equals(op)) return result(REVIEW);
            if ("PAID".equals(state)) return current;
            if ("CLOSED".equals(state)) return current.toBuilder().setStatus(CLOSED).build();
            if (!"CLOSING".equals(state)) return result(REVIEW);
            if (reply.getStatus() != PAID && reply.getStatus() != CLOSED && reply.getStatus() != FAILED) {
                return result(REVIEW);
            }
            Outcome saved = apply(reply);
            if (saved.getStatus() != reply.getStatus()) return result(REVIEW);
            if (saved.getStatus() == PAID) return saved;
            finishOrder(op, CLOSED);
            return saved.toBuilder().setStatus(CLOSED).build();
        });
    }

    private Outcome find(String purchase, String key) {
        return db.query("""
                SELECT a.attempt_id,a.status,o.amount,o.currency FROM payment.orders o
                JOIN payment.attempts a USING (purchase_id)
                WHERE o.purchase_id=? AND (
                    CASE WHEN ?='' THEN o.current_attempt=a.attempt_id ELSE a.request_key=? END)
                """, (rs, row) -> Outcome.newBuilder()
                .setOperation(Operation.newBuilder().setPurchaseId(purchase).setAttemptId(rs.getString(1))
                        .setAmount(rs.getLong(3)).setCurrency(rs.getString(4)))
                .setStatus(Status.valueOf(rs.getString(2))).build(), purchase, key, key)
                .stream().findFirst().orElse(result(NOT_FOUND));
    }

    private Outcome invoke(Outcome attempt, Function<Operation, Outcome> rpc) {
        if (!unresolved(attempt)) return attempt;
        Outcome reply;
        try {
            reply = rpc.apply(attempt.getOperation());
        } catch (StatusRuntimeException unavailable) {
            return attempt.toBuilder().setStatus(UNKNOWN).build();
        }
        if (!attempt.getOperation().equals(reply.getOperation())) return result(CONFLICT);
        return observe(reply);
    }

    Outcome observe(Outcome reply) {
        if (!reply.getOperation().getRefundId().isEmpty()) {
            return tx.execute(transaction -> refunds.apply(reply));
        }
        return tx.execute(transaction -> apply(reply));
    }

    Outcome refund(Operation request) {
        return invoke(tx.execute(transaction -> refunds.claim(request)), channel::refund);
    }

    Outcome queryRefund(Operation request) {
        return invoke(refunds.find(request), channel::queryRefund);
    }

    private Outcome apply(Outcome reply) {
        Operation operation = reply.getOperation();
        String purchase = operation.getPurchaseId();
        var keys = db.queryForList("""
                SELECT a.request_key FROM payment.orders o JOIN payment.attempts a USING (purchase_id)
                WHERE purchase_id=? AND a.attempt_id::text=? FOR UPDATE OF o
                """, String.class, purchase, operation.getAttemptId());
        if (keys.isEmpty()) return result(CONFLICT);
        Outcome saved = find(purchase, keys.getFirst());
        if (!operation.equals(saved.getOperation())) return result(CONFLICT);
        if (!unresolved(saved)) return saved;
        switch (reply.getStatus()) {
            case PENDING, CLOSED, FAILED, PAID -> db.update("""
                    UPDATE payment.attempts SET status=? WHERE attempt_id=?
                    """, reply.getStatus().name(), UUID.fromString(operation.getAttemptId()));
            case CONFLICT -> { return reply; }
            default -> { return saved.toBuilder().setStatus(UNKNOWN).build(); }
        }
        if (reply.getStatus() == PAID) finishOrder(operation, PAID);
        return reply;
    }

    private void finishOrder(Operation operation, Status state) {
        db.update("UPDATE payment.orders SET status=? WHERE purchase_id=?", state.name(), operation.getPurchaseId());
        db.update("""
                INSERT INTO payment.outbox (event_id,purchase_id,attempt_id,event_type,amount,currency)
                VALUES (?,?,?,?,?,?)
                """, v7(), operation.getPurchaseId(), UUID.fromString(operation.getAttemptId()), state.name(),
                operation.getAmount(), operation.getCurrency());
        Signals.committed(state == PAID ? "payment_paid" : "payment_closed");
    }

    private static boolean unresolved(Outcome attempt) {
        return attempt.getStatus() == UNKNOWN || attempt.getStatus() == PENDING;
    }

    private static Outcome result(Status status) {
        return Outcome.newBuilder().setStatus(status).build();
    }

    private static boolean valid(Snapshot snapshot) {
        if (snapshot.getPurchaseId().isBlank() || snapshot.getBuyerId() <= 0 || snapshot.getAmount() <= 0
                || !"JPY".equals(snapshot.getCurrency()) || snapshot.getExpiresMs() <= 0) return false;
        var shops = new HashSet<Long>();
        var lines = new HashSet<String>();
        long remaining = snapshot.getAmount();
        for (var shop : snapshot.getShopsList()) {
            if (shop.getShopId() <= 0 || !shops.add(shop.getShopId()) || shop.getAmount() <= 0
                    || shop.getAmount() > remaining) return false;
            remaining -= shop.getAmount();
            long subtotal = shop.getAmount();
            for (var line : shop.getItemsList()) {
                if (line.getReservationId().isBlank() || !lines.add(line.getReservationId())
                        || line.getSkuId() <= 0 || line.getQuantity() <= 0
                        || line.getSubtotal() <= 0 || line.getSubtotal() > subtotal) return false;
                subtotal -= line.getSubtotal();
            }
            if (subtotal != 0) return false;
        }
        return remaining == 0;
    }

    static UUID v7() {
        UUID random = UUID.randomUUID();
        return new UUID((System.currentTimeMillis() << 16) | 0x7000L | (random.getMostSignificantBits() & 0xfffL),
                random.getLeastSignificantBits());
    }
}

package com.nexamall.payment;

import java.util.Arrays;
import java.util.HashSet;
import java.util.UUID;
import java.util.function.Function;

import com.nexamall.payment.v1.AttemptKey;
import com.nexamall.payment.v1.Operation;
import com.nexamall.payment.v1.Outcome;
import com.nexamall.payment.v1.Snapshot;
import com.nexamall.payment.v1.StartRequest;
import com.nexamall.payment.v1.Status;
import io.grpc.StatusRuntimeException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import static com.nexamall.payment.v1.Status.*;

final class PaymentService {
    private final PaymentChannel channel;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;

    PaymentService(PaymentChannel channel, JdbcTemplate db, TransactionTemplate tx) {
        this.channel = channel;
        this.db = db;
        this.tx = tx;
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

    private Outcome claim(Snapshot snapshot, String key) {
        String purchase = snapshot.getPurchaseId();
        byte[] bytes = snapshot.toByteArray();
        db.update("""
                INSERT INTO payment.orders (purchase_id,buyer_id,amount,currency,expires_ms,snapshot)
                VALUES (?,?,?,?,?,?) ON CONFLICT DO NOTHING
                """, purchase, snapshot.getBuyerId(), snapshot.getAmount(), snapshot.getCurrency(),
                snapshot.getExpiresMs(), bytes);
        byte[] saved = db.queryForObject("SELECT snapshot FROM payment.orders WHERE purchase_id=? FOR UPDATE",
                byte[].class, purchase);
        if (!Arrays.equals(saved, bytes)) return result(CONFLICT);

        var replay = find(purchase, key);
        if (replay.hasOperation()) return replay;
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT FROM payment.attempts WHERE buyer_id=? AND request_key=?)
                """, Boolean.class, snapshot.getBuyerId(), key))) return result(CONFLICT);
        var current = find(purchase, "");
        if (current.getStatus() == PAID) return current;
        if (snapshot.getExpiresMs() <= System.currentTimeMillis()) return result(EXPIRED);
        if (unresolved(current)) return result(BUSY);

        UUID id = v7();
        int inserted = db.update("""
                INSERT INTO payment.attempts (attempt_id,purchase_id,buyer_id,request_key)
                VALUES (?,?,?,?) ON CONFLICT (buyer_id,request_key) DO NOTHING
                """, id, purchase, snapshot.getBuyerId(), key);
        if (inserted == 0) return result(CONFLICT);
        db.update("UPDATE payment.orders SET current_attempt=? WHERE purchase_id=?", id, purchase);
        return find(purchase, key);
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
        return tx.execute(transaction -> apply(reply));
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
        if (reply.getStatus() == PAID) {
            db.update("UPDATE payment.orders SET status='PAID' WHERE purchase_id=?", purchase);
            db.update("""
                    INSERT INTO payment.outbox (event_id,purchase_id,attempt_id,event_type,amount,currency)
                    VALUES (?,?,?,'PAID',?,?)
                    """, v7(), purchase, UUID.fromString(operation.getAttemptId()),
                    operation.getAmount(), operation.getCurrency());
        }
        return reply;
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

    private static UUID v7() {
        UUID random = UUID.randomUUID();
        return new UUID((System.currentTimeMillis() << 16) | 0x7000L | (random.getMostSignificantBits() & 0xfffL),
                random.getLeastSignificantBits());
    }
}

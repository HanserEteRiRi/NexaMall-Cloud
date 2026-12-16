package com.nexamall.channel;

import java.util.UUID;

import com.nexamall.payment.v1.ChannelGrpc;
import com.nexamall.payment.v1.Operation;
import com.nexamall.payment.v1.Outcome;
import com.nexamall.payment.v1.Status;
import io.grpc.stub.StreamObserver;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class ChannelEndpoint extends ChannelGrpc.ChannelImplBase {
    private final JdbcClient db;
    private final TransactionTemplate transaction;

    ChannelEndpoint(JdbcClient db, TransactionTemplate transaction) {
        this.db = db;
        this.transaction = transaction;
    }

    @Override
    public void query(Operation request, StreamObserver<Outcome> response) {
        handle(request, Status.UNKNOWN, response);
    }

    @Override
    public void open(Operation request, StreamObserver<Outcome> response) {
        handle(request, Status.PENDING, response);
    }

    @Override
    public void close(Operation request, StreamObserver<Outcome> response) {
        handle(request, Status.CLOSED, response);
    }

    @Override
    public void decide(Outcome request, StreamObserver<Outcome> response) {
        if (request.getStatus() != Status.PAID && request.getStatus() != Status.FAILED) {
            response.onError(io.grpc.Status.INVALID_ARGUMENT.withDescription("Expected PAID or FAILED").asRuntimeException());
            return;
        }
        handle(request.getOperation(), request.getStatus(), response);
    }

    private void handle(Operation request, Status target, StreamObserver<Outcome> response) {
        if (!canonicalId(request.getPurchaseId()) || !canonicalId(request.getAttemptId())
                || request.getAmount() <= 0 || !"JPY".equals(request.getCurrency())
                || !request.getRefundId().isEmpty() || request.getShopId() != 0) {
            response.onError(io.grpc.Status.INVALID_ARGUMENT.asRuntimeException());
            return;
        }
        Status status = target == Status.UNKNOWN ? lookup(request)
                : transaction.execute(tx -> apply(request, target));
        response.onNext(Outcome.newBuilder().setOperation(request).setStatus(status).build());
        response.onCompleted();
    }

    private static boolean canonicalId(String value) {
        try {
            return UUID.fromString(value).toString().equals(value);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private Status apply(Operation op, Status target) {
        // Serialize different attempts too. The unique partial index is the final charge invariant.
        db.sql("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")
                .param(op.getPurchaseId()).query((row, index) -> true).single();
        Status current = lookup(op);
        if (current == Status.NOT_FOUND) {
            if (target != Status.PENDING && target != Status.CLOSED) {
                return current;
            }
            if (target == Status.PENDING && db.sql("""
                    SELECT EXISTS (SELECT FROM channel.payment_attempt
                    WHERE purchase_id = ? AND status IN ('PENDING', 'PAID'))
                    """).param(op.getPurchaseId()).query(Boolean.class).single()) {
                return Status.CONFLICT;
            }
            // A close arriving before open permanently fences this attempt.
            db.sql("""
                    INSERT INTO channel.payment_attempt(attempt_id, purchase_id, amount, currency, status)
                    VALUES (?, ?, ?, ?, ?) ON CONFLICT (attempt_id) DO NOTHING
                    """).params(op.getAttemptId(), op.getPurchaseId(), op.getAmount(), op.getCurrency(), target.name())
                    .update();
        } else if (current == Status.PENDING && target != Status.PENDING) {
            if (target == Status.PAID && alreadyPaid(op)) {
                return Status.CONFLICT;
            }
            db.sql("""
                    UPDATE channel.payment_attempt SET status = ?
                    WHERE attempt_id = ? AND status = 'PENDING'
                    """).params(target.name(), op.getAttemptId()).update();
        } else {
            return current;
        }
        return lookup(op);
    }

    private boolean alreadyPaid(Operation op) {
        return db.sql("""
                SELECT EXISTS (SELECT FROM channel.payment_attempt WHERE purchase_id = ? AND status = 'PAID')
                """).param(op.getPurchaseId()).query(Boolean.class).single();
    }

    private Status lookup(Operation request) {
        return db.sql("""
                SELECT purchase_id, amount, currency, status
                FROM channel.payment_attempt WHERE attempt_id = ?
                """).param(request.getAttemptId()).query((row, index) -> {
            var original = Operation.newBuilder().setAttemptId(request.getAttemptId())
                    .setPurchaseId(row.getString("purchase_id")).setAmount(row.getLong("amount"))
                    .setCurrency(row.getString("currency")).build();
            return original.equals(request) ? Status.valueOf(row.getString("status")) : Status.CONFLICT;
        }).optional().orElse(Status.NOT_FOUND);
    }
}

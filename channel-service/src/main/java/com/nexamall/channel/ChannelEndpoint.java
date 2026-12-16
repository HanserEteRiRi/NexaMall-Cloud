package com.nexamall.channel;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.nexamall.payment.v1.ChannelGrpc;
import com.nexamall.payment.v1.Operation;
import com.nexamall.payment.v1.Outcome;
import com.nexamall.payment.v1.PaymentsGrpc;
import com.nexamall.payment.v1.Status;
import io.grpc.ManagedChannel;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@Profile("local")
class ChannelEndpoint extends ChannelGrpc.ChannelImplBase {
    private final JdbcClient db;
    private final TransactionTemplate transaction;
    private final PaymentsGrpc.PaymentsBlockingStub payments;
    private final ChannelRefunds refunds;

    ChannelEndpoint(JdbcClient db, TransactionTemplate transaction, ManagedChannel paymentChannel, ChannelRefunds refunds) {
        this.db = db;
        this.transaction = transaction;
        this.payments = PaymentsGrpc.newBlockingStub(paymentChannel);
        this.refunds = refunds;
    }

    Status runCommand(String action, String attempt) {
        var record = switch (action) {
            case "paid", "notify" -> find(attempt);
            case "refunded", "refund-notify" -> refunds.find(attempt);
            default -> throw new IllegalArgumentException("Unknown channel action");
        };
        if (record.isEmpty()) {
            return Status.NOT_FOUND;
        }
        Operation op = record.get().getOperation();
        return switch (action) {
            case "paid" -> execute(op, Status.PAID).getStatus();
            case "refunded" -> refunds.execute(op, Status.REFUNDED).getStatus();
            default -> notifyPayment(op).getStatus();
        };
    }

    @Override
    public void sendNotice(Operation request, StreamObserver<Outcome> response) {
        try {
            response.onNext(notifyPayment(request));
            response.onCompleted();
        } catch (StatusRuntimeException e) {
            response.onError(e);
        }
    }

    private Outcome notifyPayment(Operation request) {
        Outcome notice = request.getRefundId().isEmpty()
                ? execute(request, Status.UNKNOWN) : refunds.execute(request, Status.UNKNOWN);
        if (notice.getStatus() == Status.CONFLICT || notice.getStatus() == Status.NOT_FOUND) {
            return notice;
        }
        return payments.withDeadlineAfter(5, TimeUnit.SECONDS).observe(notice);
    }

    @Override
    public void refund(Operation request, StreamObserver<Outcome> response) {
        respondRefund(request, Status.PENDING, response);
    }

    @Override
    public void queryRefund(Operation request, StreamObserver<Outcome> response) {
        respondRefund(request, Status.UNKNOWN, response);
    }

    @Override
    public void decideRefund(Outcome request, StreamObserver<Outcome> response) {
        if (request.getStatus() != Status.REFUNDED && request.getStatus() != Status.FAILED) {
            response.onError(io.grpc.Status.INVALID_ARGUMENT.asRuntimeException());
            return;
        }
        respondRefund(request.getOperation(), request.getStatus(), response);
    }

    private void respondRefund(Operation request, Status target, StreamObserver<Outcome> response) {
        response.onNext(refunds.execute(request, target));
        response.onCompleted();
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
        try {
            response.onNext(execute(request, target));
            response.onCompleted();
        } catch (StatusRuntimeException e) {
            response.onError(e);
        }
    }

    private Outcome execute(Operation request, Status target) {
        if (!canonicalId(request.getPurchaseId()) || !canonicalId(request.getAttemptId())
                || request.getAmount() <= 0 || !"JPY".equals(request.getCurrency())
                || !request.getRefundId().isEmpty() || request.getShopId() != 0) {
            throw io.grpc.Status.INVALID_ARGUMENT.asRuntimeException();
        }
        Status status = target == Status.UNKNOWN ? lookup(request)
                : transaction.execute(tx -> apply(request, target));
        return Outcome.newBuilder().setOperation(request).setStatus(status).build();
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
        return find(request.getAttemptId()).map(record ->
                record.getOperation().equals(request) ? record.getStatus() : Status.CONFLICT).orElse(Status.NOT_FOUND);
    }

    private Optional<Outcome> find(String attempt) {
        return db.sql("""
                SELECT purchase_id, amount, currency, status
                FROM channel.payment_attempt WHERE attempt_id = ?
                """).param(attempt).query((row, index) -> {
            var original = Operation.newBuilder().setAttemptId(attempt)
                    .setPurchaseId(row.getString("purchase_id")).setAmount(row.getLong("amount"))
                    .setCurrency(row.getString("currency")).build();
            return Outcome.newBuilder().setOperation(original).setStatus(Status.valueOf(row.getString("status"))).build();
        }).optional();
    }
}

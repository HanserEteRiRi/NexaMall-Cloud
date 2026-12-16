package com.nexamall.channel;

import com.nexamall.payment.v1.ChannelGrpc;
import com.nexamall.payment.v1.Operation;
import com.nexamall.payment.v1.Outcome;
import com.nexamall.payment.v1.Status;
import io.grpc.stub.StreamObserver;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class ChannelEndpoint extends ChannelGrpc.ChannelImplBase {
    private final JdbcClient db;

    ChannelEndpoint(JdbcClient db) {
        this.db = db;
    }

    @Override
    public void query(Operation request, StreamObserver<Outcome> response) {
        Status status = db.sql("""
                SELECT purchase_id, amount, currency, status
                FROM channel.payment_attempt WHERE attempt_id = ?
                """).param(request.getAttemptId()).query((row, index) -> {
            var original = Operation.newBuilder().setAttemptId(request.getAttemptId())
                    .setPurchaseId(row.getString("purchase_id")).setAmount(row.getLong("amount"))
                    .setCurrency(row.getString("currency")).build();
            return original.equals(request) ? Status.valueOf(row.getString("status")) : Status.CONFLICT;
        }).optional().orElse(Status.NOT_FOUND);
        response.onNext(Outcome.newBuilder().setOperation(request).setStatus(status).build());
        response.onCompleted();
    }
}

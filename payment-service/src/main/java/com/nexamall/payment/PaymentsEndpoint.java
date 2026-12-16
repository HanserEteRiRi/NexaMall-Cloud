package com.nexamall.payment;

import com.nexamall.payment.v1.Operation;
import com.nexamall.payment.v1.Outcome;
import com.nexamall.payment.v1.PaymentsGrpc;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;

final class PaymentsEndpoint extends PaymentsGrpc.PaymentsImplBase {
    private final PaymentChannel channel;

    PaymentsEndpoint(PaymentChannel channel) {
        this.channel = channel;
    }

    @Override
    public void probe(Operation request, StreamObserver<Outcome> response) {
        try {
            response.onNext(channel.query(request));
            response.onCompleted();
        } catch (StatusRuntimeException failure) {
            response.onError(failure);
        }
    }
}

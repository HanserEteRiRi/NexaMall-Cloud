package com.nexamall.payment;

import java.util.function.Supplier;

import com.nexamall.payment.v1.AttemptKey;
import com.nexamall.payment.v1.ExpireRequest;
import com.nexamall.payment.v1.StartRequest;
import com.nexamall.payment.v1.Operation;
import com.nexamall.payment.v1.Outcome;
import com.nexamall.payment.v1.PaymentsGrpc;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;

final class PaymentsEndpoint extends PaymentsGrpc.PaymentsImplBase {
    private final PaymentService payments;

    PaymentsEndpoint(PaymentService payments) {
        this.payments = payments;
    }

    @Override
    public void probe(Operation request, StreamObserver<Outcome> response) {
        send(response, () -> payments.probe(request));
    }

    @Override
    public void start(StartRequest request, StreamObserver<Outcome> response) {
        send(response, () -> payments.start(request));
    }

    @Override
    public void query(AttemptKey request, StreamObserver<Outcome> response) {
        send(response, () -> payments.query(request));
    }

    @Override
    public void close(AttemptKey request, StreamObserver<Outcome> response) {
        send(response, () -> payments.close(request));
    }

    @Override
    public void observe(Outcome request, StreamObserver<Outcome> response) {
        send(response, () -> payments.observe(request));
    }

    @Override
    public void expire(ExpireRequest request, StreamObserver<Outcome> response) {
        send(response, () -> payments.expire(request));
    }

    @Override
    public void refund(Operation request, StreamObserver<Outcome> response) {
        send(response, () -> payments.refund(request));
    }

    @Override
    public void queryRefund(Operation request, StreamObserver<Outcome> response) {
        send(response, () -> payments.queryRefund(request));
    }

    private void send(StreamObserver<Outcome> response, Supplier<Outcome> call) {
        try {
            response.onNext(call.get());
            response.onCompleted();
        } catch (StatusRuntimeException failure) {
            response.onError(failure);
        }
    }
}

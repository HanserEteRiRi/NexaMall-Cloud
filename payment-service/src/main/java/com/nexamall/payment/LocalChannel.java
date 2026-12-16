package com.nexamall.payment;

import java.util.concurrent.TimeUnit;

import com.nexamall.payment.v1.ChannelGrpc;
import com.nexamall.payment.v1.Operation;
import com.nexamall.payment.v1.Outcome;
import io.grpc.ManagedChannel;
import io.grpc.Status;

final class LocalChannel implements PaymentChannel {
    private final ChannelGrpc.ChannelBlockingStub stub;

    LocalChannel(ManagedChannel channel) {
        stub = ChannelGrpc.newBlockingStub(channel);
    }

    private ChannelGrpc.ChannelBlockingStub rpc() {
        return stub.withDeadlineAfter(3, TimeUnit.SECONDS);
    }

    private Outcome checked(Operation request, Outcome result) {
        if (!result.hasOperation() || !request.equals(result.getOperation())) {
            throw Status.DATA_LOSS.withDescription("Channel operation mismatch").asRuntimeException();
        }
        return result;
    }

    public Outcome query(Operation request) {
        return checked(request, rpc().query(request));
    }

    public Outcome open(Operation request) {
        return checked(request, rpc().open(request));
    }

    public Outcome close(Operation request) {
        return checked(request, rpc().close(request));
    }

    public Outcome refund(Operation request) {
        return checked(request, rpc().refund(request));
    }

    public Outcome queryRefund(Operation request) {
        return checked(request, rpc().queryRefund(request));
    }
}

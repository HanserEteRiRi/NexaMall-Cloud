package com.nexamall.inventory;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.grpc.ForwardingServerCall;
import io.grpc.ForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;

// Test-only interception at the TCP server boundary, outside the Spring transaction.
final class RpcProbe implements ServerInterceptor {

    private final Map<String, Integer> attempts = new ConcurrentHashMap<>();
    private final Set<String> gated;
    private final CountDownLatch arrived;
    private final CountDownLatch resume = new CountDownLatch(1);
    private final boolean dropFirstReserve;

    private RpcProbe(boolean dropFirstReserve, Set<String> gated) {
        this.dropFirstReserve = dropFirstReserve;
        this.gated = gated;
        this.arrived = new CountDownLatch(gated.size());
    }

    static RpcProbe loseReserveReply() {
        return new RpcProbe(true, Set.of());
    }

    static RpcProbe pauseFirst(String... methods) {
        return new RpcProbe(false, Set.of(methods));
    }

    Map<String, Integer> attempts() {
        return Map.copyOf(attempts);
    }

    void awaitRequests() throws InterruptedException {
        if (!arrived.await(8, TimeUnit.SECONDS)) {
            throw new AssertionError("Requests did not reach server: " + attempts);
        }
    }

    void resumeRequests() {
        resume.countDown();
    }

    @Override
    public <Req, Resp> ServerCall.Listener<Req> interceptCall(
            ServerCall<Req, Resp> call, Metadata headers, ServerCallHandler<Req, Resp> next) {
        String method = call.getMethodDescriptor().getBareMethodName();
        int attempt = attempts.merge(method, 1, Integer::sum);
        if (attempt == 1 && dropFirstReserve && method.equals("Reserve")) {
            return next.startCall(new ForwardingServerCall.SimpleForwardingServerCall<>(call) {
                private boolean dropped;

                @Override
                public void sendMessage(Resp message) {
                    // The adapter has obtained the committed result. Suppress the payload.
                    dropped = true;
                }

                @Override
                public void close(Status status, Metadata trailers) {
                    super.close(dropped && status.isOk() ? Status.UNAVAILABLE : status, trailers);
                }
            }, headers);
        }
        var listener = next.startCall(call, headers);
        if (attempt != 1 || !gated.contains(method)) {
            return listener;
        }
        return new ForwardingServerCallListener.SimpleForwardingServerCallListener<>(listener) {
            @Override
            public void onHalfClose() {
                // The entire unary request has arrived. Do not dispatch it to the adapter yet.
                arrived.countDown();
                try {
                    if (!resume.await(10, TimeUnit.SECONDS)) {
                        call.close(Status.DEADLINE_EXCEEDED, new Metadata());
                        return;
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    call.close(Status.CANCELLED, new Metadata());
                    return;
                }
                super.onHalfClose();
            }
        };
    }
}

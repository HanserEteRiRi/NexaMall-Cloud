package com.nexamall.trade;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.nexamall.inventory.v1.InventoryReservationsGrpc;
import com.nexamall.inventory.v1.ReservationKey;
import com.nexamall.inventory.v1.ReservationReply;
import com.nexamall.inventory.v1.ReservationRequest;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;

// One checkout per relay. All stock operations still run in the separate inventory JAR.
final class FaultRelay extends InventoryReservationsGrpc.InventoryReservationsImplBase
        implements ServerInterceptor, AutoCloseable {
    enum Fault {
        INVALID, INVALID_SECOND, INVALID_SECOND_HOLD_RELEASE, INVALID_SECOND_UNREACHABLE_FIRST,
        DROP_SECOND, INVALID_SECOND_FIND,
        DROP_RESPONSE, HOLD_RESERVE, HOLD_RELEASE, DELAY_REQUEST
    }

    private static final Metadata.Key<String> TRACE = Metadata.Key.of("x-correlation-id", Metadata.ASCII_STRING_MARSHALLER);
    private final Server server;
    private final ManagedChannel channel;
    private final Fault fault;
    private final CountDownLatch resume = new CountDownLatch(1);
    private final CompletableFuture<ReservationReply> committed = new CompletableFuture<>();
    private final CompletableFuture<ReservationRequest> delayed = new CompletableFuture<>();
    private volatile String trace;

    FaultRelay(int inventoryPort, Fault fault) throws IOException {
        this.fault = fault;
        channel = NettyChannelBuilder.forAddress("127.0.0.1", inventoryPort).usePlaintext().disableRetry().build();
        server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .addService(this).intercept(this).build().start();
    }

    @Override
    public <Q, S> ServerCall.Listener<Q> interceptCall(ServerCall<Q, S> call, Metadata headers,
                                                       ServerCallHandler<Q, S> next) {
        trace = headers.get(TRACE);
        return next.startCall(call, headers);
    }

    private InventoryReservationsGrpc.InventoryReservationsBlockingStub upstream() {
        Metadata headers = new Metadata();
        headers.put(TRACE, trace);
        return InventoryReservationsGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                .withDeadlineAfter(5, TimeUnit.SECONDS);
    }

    int port() {
        return server.getPort();
    }

    ReservationReply awaitCommit() throws Exception {
        return committed.get(40, TimeUnit.SECONDS);
    }

    ReservationReply deliverLate() throws Exception {
        return upstream().reserve(delayed.get(5, TimeUnit.SECONDS));
    }

    @Override
    public void reserve(ReservationRequest request, StreamObserver<ReservationReply> observer) {
        if (fault == Fault.INVALID || (request.getShopId() == 2 &&
                (fault == Fault.INVALID_SECOND || fault == Fault.INVALID_SECOND_HOLD_RELEASE ||
                 fault == Fault.INVALID_SECOND_UNREACHABLE_FIRST))) {
            observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
            return;
        }
        if (fault == Fault.DELAY_REQUEST && delayed.complete(request)) {
            observer.onError(Status.UNAVAILABLE.asRuntimeException());
            return;
        }
        ReservationReply reply = upstream().reserve(request);
        if ((fault == Fault.DROP_RESPONSE || (fault == Fault.DROP_SECOND && request.getShopId() == 2))
                && committed.complete(reply)) {
            observer.onError(Status.UNAVAILABLE.asRuntimeException());
            return;
        }
        forward(reply, observer, fault == Fault.HOLD_RESERVE);
    }

    @Override
    public void find(ReservationKey request, StreamObserver<ReservationReply> observer) {
        var reply = upstream().find(request);
        if (fault == Fault.INVALID_SECOND_UNREACHABLE_FIRST && reply.getDetails().getShopId() == 1
                && reply.getDetails().getSkuId() == 87) {
            observer.onError(Status.UNAVAILABLE.asRuntimeException());
            return;
        }
        if (fault == Fault.INVALID_SECOND_FIND && reply.getDetails().getShopId() == 2) {
            observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
            return;
        }
        forward(reply, observer, false);
    }

    @Override
    public void cancel(ReservationRequest request, StreamObserver<ReservationReply> observer) {
        forward(upstream().cancel(request), observer, false);
    }

    @Override
    public void release(ReservationKey request, StreamObserver<ReservationReply> observer) {
        forward(upstream().release(request), observer,
                fault == Fault.HOLD_RELEASE || fault == Fault.INVALID_SECOND_HOLD_RELEASE);
    }

    private void forward(ReservationReply reply, StreamObserver<ReservationReply> observer, boolean hold) {
        if (hold && committed.complete(reply)) {
            try {
                if (!resume.await(45, TimeUnit.SECONDS)) {
                    observer.onError(Status.DEADLINE_EXCEEDED.asRuntimeException());
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        observer.onNext(reply);
        observer.onCompleted();
    }

    @Override
    public void close() {
        resume.countDown();
        server.shutdownNow();
        channel.shutdownNow();
    }
}

package com.nexamall.client;

import java.util.concurrent.TimeUnit;

import com.nexamall.inventory.v1.InventoryReservationsGrpc;
import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;

public final class InventoryTestClient implements AutoCloseable {

    private final ManagedChannel channel;

    public InventoryTestClient(int port) {
        channel = NettyChannelBuilder.forAddress("127.0.0.1", port)
                .usePlaintext().disableRetry().build();
    }

    public InventoryReservationsGrpc.InventoryReservationsBlockingStub rpc() {
        return InventoryReservationsGrpc.newBlockingStub(channel).withDeadlineAfter(15, TimeUnit.SECONDS);
    }

    @Override
    public void close() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
}

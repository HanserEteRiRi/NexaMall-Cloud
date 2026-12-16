package com.nexamall.trade;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.nexamall.inventory.v1.InventoryReservationsGrpc;
import com.nexamall.inventory.v1.ReservationKey;
import com.nexamall.inventory.v1.ReservationReply;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.MetadataUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class InventoryClient implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(InventoryClient.class);
    private static final Metadata.Key<String> TRACE = Metadata.Key.of("x-correlation-id", Metadata.ASCII_STRING_MARSHALLER);
    private final ManagedChannel channel;

    InventoryClient(@Value("${trade.inventory.mode:local}") String mode,
                    @Value("${trade.inventory.port:9090}") int port) {
        String host = switch (mode) {
            case "local" -> "127.0.0.1";
            case "container" -> "inventory";
            default -> throw new IllegalArgumentException("Invalid inventory target");
        };
        channel = NettyChannelBuilder.forAddress(host, port).usePlaintext().disableRetry().build();
    }

    private InventoryReservationsGrpc.InventoryReservationsBlockingStub rpc(UUID trace, String method, UUID id) {
        Metadata metadata = new Metadata();
        metadata.put(TRACE, trace.toString());
        LOG.info("trade-rpc pid={} trace={} method={} reservation={} deadlineMs=5000",
                ProcessHandle.current().pid(), trace, method, id);
        return InventoryReservationsGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata))
                .withDeadlineAfter(5, TimeUnit.SECONDS);
    }

    ReservationReply find(UUID trace, UUID id) {
        return rpc(trace, "Find", id).find(ReservationKey.newBuilder().setReservationId(id.toString()).build());
    }

    @Override
    public void close() {
        channel.shutdownNow();
    }
}

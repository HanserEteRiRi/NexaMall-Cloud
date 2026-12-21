package com.nexamall.trade;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.nexamall.inventory.v1.InventoryReservationsGrpc;
import com.nexamall.inventory.v1.ReservationKey;
import com.nexamall.inventory.v1.ReservationReply;
import com.nexamall.inventory.v1.ReservationRequest;
import com.nexamall.inventory.v1.RestockReply;
import com.nexamall.inventory.v1.RestockRequest;
import com.nexamall.inventory.v1.Result;
import com.nexamall.telemetry.RpcTracing;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.MetadataUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
final class InventoryClient implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(InventoryClient.class);
    private static final Metadata.Key<String> TRACE = Metadata.Key.of("x-correlation-id", Metadata.ASCII_STRING_MARSHALLER);
    private final ManagedChannel channel;

    InventoryClient(@Value("${trade.inventory.mode:local}") String mode,
                    @Value("${trade.inventory.port:9090}") int port) {
        if ("headless".equals(mode)) {
            channel = NettyChannelBuilder.forTarget("nm-inventory:///" + port)
                    .defaultLoadBalancingPolicy("round_robin").usePlaintext().disableRetry()
                    .intercept(RpcTracing.INSTANCE).build();
            return;
        }
        String host = switch (mode) {
            case "local" -> "127.0.0.1";
            case "container" -> "inventory";
            default -> throw new IllegalArgumentException("Invalid inventory target");
        };
        channel = NettyChannelBuilder.forAddress(host, port).usePlaintext().disableRetry()
                .intercept(RpcTracing.INSTANCE).build();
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

    private static ReservationRequest request(TradeMapper.Line line) {
        return ReservationRequest.newBuilder().setReservationId(line.reservationId().toString())
                .setShopId(line.shopId()).setSkuId(line.skuId()).setQuantity(line.quantity()).build();
    }

    Result reserve(UUID trace, TradeMapper.Line line) {
        ReservationRequest request = request(line);
        if (!line.state().equals("NEW")) {
            var previous = find(trace, line.reservationId());
            if (previous.getResult() != Result.NOT_FOUND) {
                return previous.getDetails().equals(request) ? previous.getResult() : Result.PARAMETER_CONFLICT;
            }
        }
        return rpc(trace, "Reserve", line.reservationId()).reserve(request).getResult();
    }

    Result cancel(UUID trace, TradeMapper.Line line) {
        return rpc(trace, "Cancel", line.reservationId()).cancel(request(line)).getResult();
    }

    RestockReply.Status restock(UUID trace, UUID refundLineId, TradeMapper.Line original) {
        var command = RestockRequest.newBuilder().setRefundLineId(refundLineId.toString())
                .setOriginal(request(original)).setQuantity(original.quantity()).build();
        return rpc(trace, "Restock", original.reservationId()).restock(command).getStatus();
    }

    Result confirm(UUID trace, TradeMapper.Line line) {
        UUID id = line.reservationId();
        var stored = find(trace, id);
        if (stored.getResult() == Result.NOT_FOUND) {
            return Result.NOT_FOUND;
        }
        if (!stored.getDetails().equals(request(line))) {
            return Result.PARAMETER_CONFLICT;
        }
        if (stored.getResult() != Result.RESERVED) {
            return stored.getResult();
        }
        return rpc(trace, "Confirm", id).confirm(ReservationKey.newBuilder().setReservationId(id.toString()).build())
                .getResult();
    }

    Result release(UUID trace, TradeMapper.Line line) {
        UUID id = line.reservationId();
        // Release only carries an ID. Verify the immutable binding before using it.
        var stored = find(trace, id);
        if (stored.getResult() == Result.NOT_FOUND) {
            return cancel(trace, line);
        }
        if (!stored.getDetails().equals(request(line))) {
            return Result.PARAMETER_CONFLICT;
        }
        if (stored.getResult() != Result.RESERVED) {
            return stored.getResult();
        }
        return rpc(trace, "Release", id).release(ReservationKey.newBuilder().setReservationId(id.toString()).build())
                .getResult();
    }

    @Override
    public void close() {
        channel.shutdownNow();
    }
}

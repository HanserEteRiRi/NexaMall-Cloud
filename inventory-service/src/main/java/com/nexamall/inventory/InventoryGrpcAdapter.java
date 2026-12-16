package com.nexamall.inventory;

import java.util.UUID;
import java.util.function.Supplier;

import com.nexamall.inventory.v1.InventoryReservationsGrpc;
import com.nexamall.inventory.v1.ReservationKey;
import com.nexamall.inventory.v1.ReservationReply;
import com.nexamall.inventory.v1.ReservationRequest;
import com.nexamall.inventory.v1.Result;
import com.nexamall.inventory.v1.RestockRequest;
import com.nexamall.inventory.v1.RestockReply;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.springframework.stereotype.Component;

@Component
final class InventoryGrpcAdapter extends InventoryReservationsGrpc.InventoryReservationsImplBase {

    private final InventoryService service;

    InventoryGrpcAdapter(InventoryService service) {
        this.service = service;
    }

    @Override
    public void reserve(ReservationRequest request, StreamObserver<ReservationReply> observer) {
        respond(observer, () -> {
            var record = service.reserve(validate(request), request.getShopId(), request.getSkuId(), request.getQuantity());
            return reply(Result.valueOf(record.status().name()));
        });
    }

    @Override
    public void find(ReservationKey key, StreamObserver<ReservationReply> observer) {
        respond(observer, () -> service.find(id(key.getReservationId()))
                .map(record -> ReservationReply.newBuilder().setResult(Result.valueOf(record.status().name()))
                        .setDetails(ReservationRequest.newBuilder()
                                .setReservationId(record.reservationId().toString())
                                .setShopId(record.shopId()).setSkuId(record.skuId()).setQuantity(record.quantity()))
                        .build())
                .orElseGet(() -> reply(Result.NOT_FOUND)));
    }

    @Override
    public void confirm(ReservationKey key, StreamObserver<ReservationReply> observer) {
        respond(observer, () -> reply(Result.valueOf(service.confirm(id(key.getReservationId())).name())));
    }

    @Override
    public void release(ReservationKey key, StreamObserver<ReservationReply> observer) {
        respond(observer, () -> reply(Result.valueOf(service.release(id(key.getReservationId())).name())));
    }

    @Override
    public void cancel(ReservationRequest request, StreamObserver<ReservationReply> observer) {
        respond(observer, () -> {
            var result = service.cancel(validate(request), request.getShopId(), request.getSkuId(), request.getQuantity());
            return reply(Result.valueOf(result.name()));
        });
    }

    @Override
    public void restock(RestockRequest request, StreamObserver<RestockReply> observer) {
        var original = request.getOriginal();
        RestockReply response;
        try {
            var result = service.restock(id(request.getRefundLineId()), validate(original), original.getShopId(),
                    original.getSkuId(), original.getQuantity(), request.getQuantity());
            response = RestockReply.newBuilder().setStatus(RestockReply.Status.valueOf(result.name())).build();
        } catch (IllegalArgumentException invalid) {
            observer.onError(Status.INVALID_ARGUMENT.withDescription("Invalid restock request").asRuntimeException());
            return;
        } catch (RuntimeException failure) {
            observer.onError(Status.INTERNAL.withDescription("Inventory operation failed").asRuntimeException());
            return;
        }
        observer.onNext(response);
        observer.onCompleted();
    }

    private static UUID validate(ReservationRequest request) {
        if (request.getShopId() <= 0 || request.getSkuId() <= 0 || request.getQuantity() <= 0) {
            throw new IllegalArgumentException("Shop, SKU and quantity must be positive");
        }
        return id(request.getReservationId());
    }

    private static UUID id(String text) {
        UUID value = UUID.fromString(text);
        if (!value.toString().equalsIgnoreCase(text) || value.version() != 7 || value.variant() != 2) {
            throw new IllegalArgumentException("Expected UUIDv7");
        }
        return value;
    }

    private static ReservationReply reply(Result result) {
        return ReservationReply.newBuilder().setResult(result).build();
    }

    private static void respond(StreamObserver<ReservationReply> observer, Supplier<ReservationReply> operation) {
        ReservationReply response;
        try {
            response = operation.get();
        } catch (Reservation.ParameterConflict conflict) {
            response = reply(Result.PARAMETER_CONFLICT);
        } catch (IllegalArgumentException invalid) {
            observer.onError(Status.INVALID_ARGUMENT.withDescription("Invalid reservation request").asRuntimeException());
            return;
        } catch (RuntimeException failure) {
            observer.onError(Status.INTERNAL.withDescription("Inventory operation failed").asRuntimeException());
            return;
        }
        observer.onNext(response);
        observer.onCompleted();
    }
}

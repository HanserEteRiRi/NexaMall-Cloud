package com.nexamall.inventory.v1;

import java.util.List;

import io.grpc.MethodDescriptor;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ReservationProtocolTest {

    @Test
    void exposesSixUnaryMethodsWithVersionedNames() {
        var service = InventoryReservationsGrpc.getServiceDescriptor();
        assertEquals("nexamall.inventory.v1.InventoryReservations", service.getName());
        assertEquals(List.of("Reserve", "Find", "Confirm", "Release", "Cancel", "Restock"),
                service.getMethods().stream().map(MethodDescriptor::getBareMethodName).toList());
        service.getMethods().forEach(method -> assertEquals(MethodDescriptor.MethodType.UNARY, method.getType()));
    }

    @Test
    void roundTripsDetailsAndDistinctOutcomesWithoutTreatingDefaultsAsSuccess() throws Exception {
        var request = ReservationRequest.newBuilder().setReservationId("019b1234-0001-7000-8000-000000000001")
                .setShopId(5_000_000_000L).setSkuId(8_000_000_000L).setQuantity(3).build();
        var reply = ReservationReply.newBuilder().setResult(Result.CANCELLED).setDetails(request).build();
        assertEquals(reply, ReservationReply.parseFrom(reply.toByteArray()));
        assertEquals(Result.RESULT_UNSPECIFIED, ReservationReply.getDefaultInstance().getResult());
        for (var result : List.of(Result.REJECTED, Result.NOT_FOUND, Result.PARAMETER_CONFLICT, Result.STATUS_CONFLICT)) {
            var decoded = ReservationReply.parseFrom(ReservationReply.newBuilder().setResult(result).build().toByteArray());
            assertEquals(result, decoded.getResult());
            assertFalse(decoded.hasDetails());
        }
    }
}

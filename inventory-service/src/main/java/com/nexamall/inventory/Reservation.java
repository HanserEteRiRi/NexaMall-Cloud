package com.nexamall.inventory;

import java.util.UUID;

record Reservation(UUID reservationId, long shopId, long skuId, int quantity, Status status) {

    enum Status { RESERVED, REJECTED, CONFIRMED, RELEASED, CANCELLED }

    static final class ParameterConflict extends IllegalArgumentException {
        ParameterConflict() {
            super("Reservation ID already bound to different parameters");
        }
    }

    void checkParameters(Reservation request) {
        if (shopId != request.shopId || skuId != request.skuId || quantity != request.quantity) {
            throw new ParameterConflict();
        }
    }

    boolean accepted() {
        return status != Status.REJECTED && status != Status.CANCELLED;
    }
}

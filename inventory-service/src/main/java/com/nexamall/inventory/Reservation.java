package com.nexamall.inventory;

import java.util.UUID;

record Reservation(UUID reservationId, long shopId, long skuId, int quantity, Status status) {

    enum Status { RESERVED, REJECTED, CONFIRMED, RELEASED }

    boolean accepted() {
        return status != Status.REJECTED;
    }
}

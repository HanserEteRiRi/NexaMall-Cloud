package com.nexamall.inventory;

import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class InventoryService {

    private final InventoryMapper inventory;
    private final ReservationMapper reservations;

    InventoryService(InventoryMapper inventory, ReservationMapper reservations) {
        this.inventory = inventory;
        this.reservations = reservations;
    }

    public Optional<Reservation> find(UUID id) {
        return reservations.find(id);
    }

    @Transactional
    public Reservation reserve(UUID id, long shopId, long skuId, int quantity) {
        if (id == null || id.version() != 7 || id.variant() != 2) {
            throw new IllegalArgumentException("A UUIDv7 reservation ID is required");
        }
        if (quantity <= 0) {
            throw new IllegalArgumentException("Reservation quantity must be positive");
        }

        // Only the transaction that inserts the ID may touch stock. A duplicate waits
        // for that transaction, then reads its committed result under READ COMMITTED.
        var request = new Reservation(id, shopId, skuId, quantity, Reservation.Status.RESERVED);
        if (reservations.claim(request) == 0) {
            var existing = reservations.find(id).orElseThrow();
            if (existing.shopId() != shopId || existing.skuId() != skuId || existing.quantity() != quantity) {
                throw new IllegalArgumentException("Reservation ID already bound to different parameters");
            }
            return existing;
        }
        if (inventory.reserve(request) == 1) {
            return request;
        }
        if (reservations.reject(id) != 1) {
            throw new IllegalStateException("Missing reservation after claim");
        }
        return new Reservation(id, shopId, skuId, quantity, Reservation.Status.REJECTED);
    }
}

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
    public boolean reserve(long shopId, long skuId, int quantity) {
        if (quantity <= 0) {
            throw new IllegalArgumentException("Reservation quantity must be positive");
        }
        return inventory.reserve(shopId, skuId, quantity) == 1;
    }
}

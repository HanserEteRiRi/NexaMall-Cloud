package com.nexamall.inventory;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class InventoryService {

    private final InventoryMapper inventory;

    InventoryService(InventoryMapper inventory) {
        this.inventory = inventory;
    }

    @Transactional
    public boolean reserve(long shopId, long skuId, int quantity) {
        if (quantity <= 0) {
            throw new IllegalArgumentException("Reservation quantity must be positive");
        }
        return inventory.reserve(shopId, skuId, quantity) == 1;
    }
}

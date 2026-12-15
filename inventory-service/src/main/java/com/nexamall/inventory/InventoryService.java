package com.nexamall.inventory;

import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static com.nexamall.inventory.Reservation.Status.CONFIRMED;
import static com.nexamall.inventory.Reservation.Status.REJECTED;
import static com.nexamall.inventory.Reservation.Status.RELEASED;
import static com.nexamall.inventory.Reservation.Status.RESERVED;

@Service
class InventoryService {

    enum Completion { CONFIRMED, RELEASED, NOT_FOUND, STATUS_CONFLICT }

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
        var request = new Reservation(id, shopId, skuId, quantity, RESERVED);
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
        if (reservations.changeReserved(id, REJECTED) != 1) {
            throw new IllegalStateException("Missing reservation after claim");
        }
        return new Reservation(id, shopId, skuId, quantity, REJECTED);
    }

    @Transactional
    public Completion confirm(UUID id) {
        return complete(id, CONFIRMED);
    }

    @Transactional
    public Completion release(UUID id) {
        return complete(id, RELEASED);
    }

    private Completion complete(UUID id, Reservation.Status target) {
        // Serialize contenders on this reservation before changing the shared stock row.
        var locked = reservations.lock(id);
        if (locked.isEmpty()) {
            return Completion.NOT_FOUND;
        }
        var record = locked.get();
        var result = target == CONFIRMED ? Completion.CONFIRMED : Completion.RELEASED;
        if (record.status() == target) {
            return result;
        }
        if (record.status() != RESERVED) {
            return Completion.STATUS_CONFLICT;
        }
        if (reservations.changeReserved(id, target) != 1) {
            throw new IllegalStateException("Reservation status changed under lock");
        }
        int changed = target == CONFIRMED ? inventory.confirm(record) : inventory.release(record);
        if (changed != 1) {
            throw new IllegalStateException("Reserved stock inconsistent with reservation " + id);
        }
        return result;
    }
}

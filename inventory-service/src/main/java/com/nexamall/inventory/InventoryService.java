package com.nexamall.inventory;

import java.util.Optional;
import java.util.UUID;

import com.nexamall.telemetry.Signals;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static com.nexamall.inventory.Reservation.Status.CANCELLED;
import static com.nexamall.inventory.Reservation.Status.CONFIRMED;
import static com.nexamall.inventory.Reservation.Status.REJECTED;
import static com.nexamall.inventory.Reservation.Status.RELEASED;
import static com.nexamall.inventory.Reservation.Status.RESERVED;

@Service
class InventoryService {

    enum Completion { CONFIRMED, RELEASED, CANCELLED, REJECTED, NOT_FOUND, STATUS_CONFLICT }
    enum Restock { RESTOCKED, CONFLICT, NOT_CONFIRMED, LIMIT_EXCEEDED }

    @Transactional
    public Restock restock(UUID line, UUID id, long shop, long sku, int originalQty, int qty) {
        validate(line, qty);
        validate(id, originalQty);
        // All refund lines for this sale serialize on the immutable original reservation.
        var original = reservations.lock(id).orElse(null);
        if (original == null || original.status() != CONFIRMED) return Restock.NOT_CONFIRMED;
        if (original.shopId() != shop || original.skuId() != sku || original.quantity() != originalQty) {
            return Restock.CONFLICT;
        }
        var prior = reservations.matches(line, id, qty);
        if (prior.isPresent()) return prior.get() ? Restock.RESTOCKED : Restock.CONFLICT;
        if (reservations.returned(id) + qty > originalQty) return Restock.LIMIT_EXCEEDED;
        if (reservations.recordReturn(line, id, qty) != 1) return Restock.CONFLICT;
        if (inventory.restock(original, qty) != 1) throw new IllegalStateException("Missing stock row");
        Signals.committed("inventory_restocked");
        return Restock.RESTOCKED;
    }

    private final InventoryMapper inventory;
    private final ReservationMapper reservations;

    InventoryService(InventoryMapper inventory, ReservationMapper reservations) {
        this.inventory = inventory;
        this.reservations = reservations;
    }

    public Optional<Reservation> find(UUID id) {
        return reservations.find(id);
    }

    private static void validate(UUID id, int quantity) {
        if (id == null || id.version() != 7 || id.variant() != 2) {
            throw new IllegalArgumentException("A UUIDv7 reservation ID is required");
        }
        if (quantity <= 0) {
            throw new IllegalArgumentException("Reservation quantity must be positive");
        }
    }

    @Transactional
    public Reservation reserve(UUID id, long shopId, long skuId, int quantity) {
        validate(id, quantity);

        // Only the transaction that inserts the ID may touch stock. A duplicate waits
        // for that transaction, then reads its committed result under READ COMMITTED.
        var request = new Reservation(id, shopId, skuId, quantity, RESERVED);
        if (reservations.claim(request) == 0) {
            var existing = reservations.find(id).orElseThrow();
            existing.checkParameters(request);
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
    public Completion cancel(UUID id, long shopId, long skuId, int quantity) {
        validate(id, quantity);
        var cancellation = new Reservation(id, shopId, skuId, quantity, CANCELLED);
        // Compete for the same unique key as reserve, including when neither has arrived yet.
        if (reservations.claim(cancellation) == 1) {
            return Completion.CANCELLED;
        }
        var existing = reservations.lock(id).orElseThrow();
        existing.checkParameters(cancellation);
        return switch (existing.status()) {
            case CANCELLED -> Completion.CANCELLED;
            case REJECTED -> Completion.REJECTED;
            case CONFIRMED -> Completion.STATUS_CONFLICT;
            case RELEASED -> Completion.RELEASED;
            case RESERVED -> completeLocked(existing, RELEASED);
        };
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
        return completeLocked(locked.get(), target);
    }

    private Completion completeLocked(Reservation record, Reservation.Status target) {
        var id = record.reservationId();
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
        if (target == CONFIRMED) Signals.committed("inventory_confirmed");
        return result;
    }
}

ALTER TABLE inventory_reservation
    DROP CONSTRAINT inventory_reservation_status_check,
    ADD CONSTRAINT inventory_reservation_status_check
        CHECK (status IN ('RESERVED', 'REJECTED', 'CONFIRMED', 'RELEASED', 'CANCELLED'));

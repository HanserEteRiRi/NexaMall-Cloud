CREATE TABLE inventory_restock (
    refund_line_id UUID PRIMARY KEY,
    reservation_id UUID NOT NULL REFERENCES inventory_reservation(reservation_id),
    quantity INTEGER NOT NULL CHECK (quantity > 0)
);
CREATE INDEX inventory_restock_original ON inventory_restock(reservation_id);

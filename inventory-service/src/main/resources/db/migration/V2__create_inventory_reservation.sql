CREATE TABLE inventory_reservation (
    reservation_id UUID PRIMARY KEY,
    shop_id        BIGINT NOT NULL,
    sku_id         BIGINT NOT NULL,
    quantity       INTEGER NOT NULL CHECK (quantity > 0),
    status         TEXT NOT NULL CHECK (status IN ('RESERVED', 'REJECTED', 'CONFIRMED', 'RELEASED'))
);

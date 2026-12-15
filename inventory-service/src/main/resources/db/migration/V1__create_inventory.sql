CREATE TABLE inventory (
    shop_id   BIGINT  NOT NULL,
    sku_id    BIGINT  NOT NULL,
    available INTEGER NOT NULL CHECK (available >= 0),
    reserved  INTEGER NOT NULL CHECK (reserved >= 0),
    PRIMARY KEY (shop_id, sku_id)
);

CREATE TABLE trade.purchase (
    id UUID PRIMARY KEY,
    buyer_id BIGINT NOT NULL CHECK (buyer_id > 0),
    submit_key TEXT NOT NULL CHECK (length(trim(submit_key)) > 0),
    request TEXT NOT NULL,
    currency TEXT NOT NULL CHECK (currency = 'JPY'),
    total BIGINT NOT NULL CHECK (total > 0),
    phase TEXT NOT NULL CHECK (phase IN ('PREPARING', 'AWAITING_PAYMENT', 'COMPENSATING',
                                        'CANCELLING', 'SHORTAGE', 'ABANDONED')),
    expires_at TIMESTAMPTZ,
    CHECK ((phase = 'AWAITING_PAYMENT') = (expires_at IS NOT NULL)),
    UNIQUE (buyer_id, submit_key)
);

CREATE TABLE trade.shop_order (
    purchase_id UUID NOT NULL REFERENCES trade.purchase,
    shop_id BIGINT NOT NULL CHECK (shop_id > 0),
    total BIGINT NOT NULL CHECK (total > 0),
    PRIMARY KEY (purchase_id, shop_id)
);

CREATE TABLE trade.line (
    purchase_id UUID NOT NULL,
    shop_id BIGINT NOT NULL,
    sku_id BIGINT NOT NULL CHECK (sku_id > 0),
    quantity INTEGER NOT NULL CHECK (quantity > 0),
    unit_price BIGINT NOT NULL CHECK (unit_price > 0),
    subtotal BIGINT GENERATED ALWAYS AS (quantity * unit_price) STORED,
    reservation_id UUID NOT NULL UNIQUE,
    state TEXT NOT NULL CHECK (state IN ('NEW', 'RESERVING', 'UNKNOWN', 'RESERVED', 'REJECTED',
                                         'RELEASING', 'CANCELLING', 'RELEASED', 'CANCELLED', 'CONFLICT')),
    PRIMARY KEY (purchase_id, shop_id, sku_id),
    FOREIGN KEY (purchase_id, shop_id) REFERENCES trade.shop_order
);

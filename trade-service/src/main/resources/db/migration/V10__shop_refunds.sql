ALTER TABLE trade.shop_order DROP CONSTRAINT shop_fulfillment_check,
    ADD CONSTRAINT shop_fulfillment_check CHECK (fulfillment IN ('BLOCKED','READY','REFUNDING','REFUNDED'));

CREATE TABLE trade.refund (
    refund_id UUID PRIMARY KEY,
    purchase_id UUID NOT NULL,
    shop_id BIGINT NOT NULL,
    buyer_id BIGINT NOT NULL,
    refund_key TEXT NOT NULL CHECK (length(trim(refund_key)) > 0),
    attempt_id UUID NOT NULL,
    amount BIGINT NOT NULL CHECK (amount > 0),
    currency TEXT NOT NULL CHECK (currency='JPY'),
    status TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','REFUNDED','FAILED')),
    UNIQUE (buyer_id, refund_key),
    FOREIGN KEY (purchase_id, shop_id) REFERENCES trade.shop_order
);
-- Only a definitive failure frees the shop's full refund allowance.
CREATE UNIQUE INDEX refund_active_shop ON trade.refund (purchase_id, shop_id) WHERE status <> 'FAILED';

CREATE TABLE trade.refund_line (
    refund_line_id UUID PRIMARY KEY,
    refund_id UUID NOT NULL REFERENCES trade.refund,
    reservation_id UUID NOT NULL REFERENCES trade.line (reservation_id),
    sku_id BIGINT NOT NULL CHECK (sku_id > 0),
    quantity INTEGER NOT NULL CHECK (quantity > 0),
    subtotal BIGINT NOT NULL CHECK (subtotal > 0),
    state TEXT NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING','RESTOCKED','FAILED')),
    UNIQUE (refund_id, reservation_id)
);

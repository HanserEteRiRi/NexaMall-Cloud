ALTER TABLE payment.orders
    ADD COLUMN refund_pending bigint NOT NULL DEFAULT 0 CHECK (refund_pending >= 0),
    ADD COLUMN refunded bigint NOT NULL DEFAULT 0 CHECK (refunded >= 0),
    ADD CHECK (refund_pending + refunded <= amount);

CREATE TABLE payment.shop_limits (
    purchase_id text NOT NULL REFERENCES payment.orders,
    shop_id bigint NOT NULL CHECK (shop_id > 0),
    amount bigint NOT NULL CHECK (amount > 0),
    refund_pending bigint NOT NULL DEFAULT 0 CHECK (refund_pending >= 0),
    refunded bigint NOT NULL DEFAULT 0 CHECK (refunded >= 0),
    PRIMARY KEY (purchase_id, shop_id),
    CHECK (refund_pending + refunded <= amount)
);

CREATE TABLE payment.refunds (
    refund_id uuid PRIMARY KEY,
    purchase_id text NOT NULL,
    attempt_id uuid NOT NULL,
    shop_id bigint NOT NULL,
    amount bigint NOT NULL CHECK (amount > 0),
    currency text NOT NULL CHECK (currency = 'JPY'),
    status text NOT NULL DEFAULT 'UNKNOWN' CHECK (status IN ('UNKNOWN','PENDING','FAILED','REFUNDED')),
    FOREIGN KEY (purchase_id, attempt_id) REFERENCES payment.attempts (purchase_id, attempt_id),
    FOREIGN KEY (purchase_id, shop_id) REFERENCES payment.shop_limits (purchase_id, shop_id)
);

CREATE UNIQUE INDEX one_whole_shop_refund ON payment.refunds (purchase_id, shop_id)
    WHERE status <> 'FAILED';

CREATE TABLE payment.refund_lines (
    refund_id uuid NOT NULL REFERENCES payment.refunds,
    reservation_id text NOT NULL,
    sku_id bigint NOT NULL CHECK (sku_id > 0),
    quantity integer NOT NULL CHECK (quantity > 0),
    subtotal bigint NOT NULL CHECK (subtotal > 0),
    PRIMARY KEY (refund_id, reservation_id)
);

ALTER TABLE payment.outbox
    DROP CONSTRAINT outbox_event_type_check,
    ADD COLUMN refund_id uuid UNIQUE REFERENCES payment.refunds,
    ADD COLUMN shop_id bigint,
    ADD CONSTRAINT outbox_event_type_check CHECK (
        (event_type IN ('PAID','CLOSED') AND refund_id IS NULL AND shop_id IS NULL)
        OR (event_type IN ('REFUNDED','FAILED') AND refund_id IS NOT NULL AND shop_id IS NOT NULL AND shop_id > 0)
    );

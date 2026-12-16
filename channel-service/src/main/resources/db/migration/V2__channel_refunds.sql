CREATE TABLE channel.refunds (
    refund_id text PRIMARY KEY CHECK (refund_id ~ '^[a-f0-9]{8}-[a-f0-9]{4}-7[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$'),
    purchase_id text NOT NULL,
    attempt_id text NOT NULL REFERENCES channel.payment_attempt(attempt_id),
    shop_id bigint NOT NULL CHECK (shop_id > 0),
    amount bigint NOT NULL CHECK (amount > 0),
    currency text NOT NULL CHECK (currency = 'JPY'),
    status text NOT NULL CHECK (status IN ('PENDING', 'REFUNDED', 'FAILED'))
);

CREATE UNIQUE INDEX one_active_shop_refund ON channel.refunds (attempt_id, shop_id)
    WHERE status IN ('PENDING', 'REFUNDED');

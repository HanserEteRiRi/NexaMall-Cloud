CREATE SCHEMA channel;

CREATE TABLE channel.payment_attempt (
    attempt_id text PRIMARY KEY CHECK (btrim(attempt_id) <> ''),
    purchase_id text NOT NULL CHECK (btrim(purchase_id) <> ''),
    amount bigint NOT NULL CHECK (amount > 0),
    currency text NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    status text NOT NULL CHECK (status IN ('PENDING', 'PAID', 'CLOSED', 'FAILED'))
);

CREATE UNIQUE INDEX one_charge_per_purchase ON channel.payment_attempt (purchase_id)
    WHERE status = 'PAID';

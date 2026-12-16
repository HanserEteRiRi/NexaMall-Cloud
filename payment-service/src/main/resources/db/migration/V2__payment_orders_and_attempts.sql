CREATE TABLE payment.orders (
    purchase_id text PRIMARY KEY,
    buyer_id bigint NOT NULL CHECK (buyer_id > 0),
    amount bigint NOT NULL CHECK (amount > 0),
    currency text NOT NULL CHECK (currency = 'JPY'),
    expires_ms bigint NOT NULL CHECK (expires_ms > 0),
    snapshot bytea NOT NULL,
    status text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'PAID')),
    current_attempt uuid,
    UNIQUE (purchase_id, buyer_id)
);

CREATE TABLE payment.attempts (
    attempt_id uuid PRIMARY KEY,
    purchase_id text NOT NULL,
    buyer_id bigint NOT NULL,
    request_key text NOT NULL,
    status text NOT NULL DEFAULT 'UNKNOWN' CHECK (status IN ('UNKNOWN','PENDING','CLOSED','FAILED','PAID')),
    FOREIGN KEY (purchase_id, buyer_id) REFERENCES payment.orders (purchase_id, buyer_id),
    UNIQUE (buyer_id, request_key),
    UNIQUE (purchase_id, attempt_id)
);

CREATE UNIQUE INDEX one_chargeable_attempt ON payment.attempts (purchase_id)
    WHERE status NOT IN ('FAILED','CLOSED');

ALTER TABLE payment.orders ADD FOREIGN KEY (purchase_id, current_attempt)
    REFERENCES payment.attempts (purchase_id, attempt_id);

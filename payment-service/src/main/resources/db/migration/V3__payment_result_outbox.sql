CREATE TABLE payment.outbox (
    event_id uuid PRIMARY KEY,
    purchase_id text NOT NULL,
    attempt_id uuid NOT NULL,
    event_type text NOT NULL CHECK (event_type IN ('PAID')),
    amount bigint NOT NULL CHECK (amount > 0),
    currency text NOT NULL CHECK (currency = 'JPY'),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    generation bigint NOT NULL DEFAULT 0,
    lease_until timestamptz,
    sent_at timestamptz,
    FOREIGN KEY (purchase_id, attempt_id) REFERENCES payment.attempts (purchase_id, attempt_id)
);
CREATE UNIQUE INDEX one_paid_result ON payment.outbox (purchase_id) WHERE event_type = 'PAID';
CREATE INDEX pending_results ON payment.outbox (created_at, event_id) WHERE sent_at IS NULL;

-- PostgreSQL 17 lacks uuidv7(). Preserve the random tail and RFC variant of a v4 UUID.
INSERT INTO payment.outbox (event_id, purchase_id, attempt_id, event_type, amount, currency)
SELECT (lpad(to_hex(floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint), 12, '0')
        || '7' || substr(replace(gen_random_uuid()::text, '-', ''), 14))::uuid,
       purchase_id, current_attempt, 'PAID', amount, currency
FROM payment.orders WHERE status = 'PAID';

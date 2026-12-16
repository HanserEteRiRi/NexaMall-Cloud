ALTER TABLE trade.purchase
    ADD COLUMN paid_attempt_id UUID UNIQUE,
    DROP CONSTRAINT purchase_phase_check,
    DROP CONSTRAINT purchase_check,
    ADD CONSTRAINT purchase_phase_check CHECK (phase IN
        ('PREPARING','AWAITING_PAYMENT','COMPENSATING','CANCELLING','SHORTAGE','ABANDONED',
         'FAILING','FAILED','REVIEW','PAID')),
    ADD CONSTRAINT purchase_deadline_check CHECK
        ((phase IN ('AWAITING_PAYMENT','PAID')) = (expires_at IS NOT NULL)),
    ADD CONSTRAINT purchase_paid_attempt_check CHECK
        ((phase = 'PAID') = (paid_attempt_id IS NOT NULL));

ALTER TABLE trade.shop_order
    ADD COLUMN fulfillment TEXT NOT NULL DEFAULT 'BLOCKED',
    ADD CONSTRAINT shop_fulfillment_check CHECK (fulfillment IN ('BLOCKED','READY'));

ALTER TABLE trade.line DROP CONSTRAINT line_state_check,
    ADD CONSTRAINT line_state_check CHECK (state IN
        ('NEW','RESERVING','UNKNOWN','RESERVED','REJECTED','RELEASING','CANCELLING',
         'RELEASED','CANCELLED','CONFLICT','REVIEW','CONFIRMING','CONFIRMED'));

-- Payment results have independent event IDs and no per-purchase sequence number.
CREATE TABLE trade.payment_inbox (
    event_id UUID PRIMARY KEY,
    purchase_id UUID NOT NULL,
    payload BYTEA NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

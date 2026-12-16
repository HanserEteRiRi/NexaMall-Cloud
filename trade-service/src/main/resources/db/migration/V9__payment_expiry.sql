-- A historical purchase without a known payment record cannot be assumed unpaid.
ALTER TABLE trade.purchase
    ADD COLUMN payment_managed BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN closed_attempt_id UUID,
    DROP CONSTRAINT purchase_phase_check,
    DROP CONSTRAINT purchase_deadline_check,
    ADD CONSTRAINT purchase_phase_check CHECK (phase IN
        ('PREPARING','AWAITING_PAYMENT','COMPENSATING','CANCELLING','SHORTAGE','ABANDONED',
         'FAILING','FAILED','REVIEW','PAID','CLOSING','CLOSED')),
    ADD CONSTRAINT purchase_deadline_check CHECK
        ((phase IN ('AWAITING_PAYMENT','PAID','CLOSING','CLOSED')) = (expires_at IS NOT NULL)),
    ADD CONSTRAINT purchase_closed_attempt_check CHECK
        ((phase IN ('CLOSING','CLOSED')) = (closed_attempt_id IS NOT NULL));
ALTER TABLE trade.purchase ALTER COLUMN payment_managed SET DEFAULT true;
CREATE UNIQUE INDEX purchase_final_attempt ON trade.purchase ((COALESCE(paid_attempt_id, closed_attempt_id)));

ALTER TABLE trade.payment_review
    DROP CONSTRAINT payment_review_status_check,
    ADD CONSTRAINT payment_review_status_check CHECK
        (status IN ('PENDING_CHECK','WAITING_RESULT','REVIEW','RESOLVED')),
    ADD COLUMN attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    ADD COLUMN retry_at TIMESTAMPTZ,
    ADD COLUMN last_result TEXT;

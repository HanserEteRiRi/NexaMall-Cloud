ALTER TABLE trade.work
    ADD COLUMN state TEXT NOT NULL DEFAULT 'READY' CHECK (state IN ('READY','LEASED','DONE','REVIEW')),
    ADD COLUMN generation BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN lease_until TIMESTAMPTZ,
    ADD COLUMN retry_at TIMESTAMPTZ,
    ADD COLUMN last_failure TEXT,
    ADD COLUMN completed_at TIMESTAMPTZ,
    ADD CONSTRAINT valid_lease CHECK ((state = 'LEASED') = (lease_until IS NOT NULL));

CREATE INDEX work_pending ON trade.work (kind, due_at, purchase_id)
    WHERE state IN ('READY','LEASED');

CREATE TABLE trade.payment_review (
    purchase_id UUID PRIMARY KEY REFERENCES trade.purchase,
    registered_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    status TEXT NOT NULL DEFAULT 'PENDING_CHECK' CHECK (status = 'PENDING_CHECK')
);

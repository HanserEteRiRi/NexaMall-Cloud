ALTER TABLE trade.purchase
    ADD COLUMN recovery_generation BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN recovery_owner TEXT,
    ADD COLUMN recovery_until TIMESTAMPTZ,
    ADD COLUMN recovery_failures INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN recovery_after TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD CONSTRAINT recovery_lease_pair CHECK ((recovery_owner IS NULL) = (recovery_until IS NULL));
CREATE INDEX recovery_due ON trade.purchase (recovery_after, id)
    WHERE phase IN ('PREPARING','COMPENSATING','CANCELLING','FAILING','CLOSING','PAID');

ALTER TABLE trade.purchase DROP CONSTRAINT purchase_phase_check,
    ADD CONSTRAINT purchase_phase_check CHECK (phase IN
        ('PREPARING','AWAITING_PAYMENT','COMPENSATING','CANCELLING','SHORTAGE','ABANDONED',
         'FAILING','FAILED','REVIEW'));

ALTER TABLE trade.line DROP CONSTRAINT line_state_check,
    ADD CONSTRAINT line_state_check CHECK (state IN
        ('NEW','RESERVING','UNKNOWN','RESERVED','REJECTED','RELEASING','CANCELLING',
         'RELEASED','CANCELLED','CONFLICT','REVIEW')),
    ADD COLUMN failure_trace UUID,
    ADD COLUMN compensation_failure TEXT,
    ADD COLUMN compensation_trace UUID,
    ADD COLUMN compensation_failures INTEGER NOT NULL DEFAULT 0;

-- A known ownership/status conflict must never be turned into an unconditional release.
UPDATE trade.line SET state='REVIEW'
 WHERE state='CONFLICT' AND last_failure IN ('PARAMETER_CONFLICT','STATUS_CONFLICT','CONFIRMED');

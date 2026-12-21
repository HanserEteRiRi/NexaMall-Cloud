ALTER TABLE trade.refund
    ADD COLUMN check_state TEXT NOT NULL DEFAULT 'PENDING_CHECK'
        CHECK (check_state IN ('PENDING_CHECK','REVIEW','WAITING_RESULT','RESOLVED')),
    ADD COLUMN check_generation BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN check_after TIMESTAMPTZ DEFAULT (now() + interval '2 seconds'),
    ADD COLUMN check_result TEXT;

UPDATE trade.refund SET check_state='RESOLVED',check_after=NULL,check_result=status
WHERE status <> 'PENDING';

CREATE INDEX refund_check_queue ON trade.refund (check_after,refund_id)
    WHERE status='PENDING' AND check_after IS NOT NULL;

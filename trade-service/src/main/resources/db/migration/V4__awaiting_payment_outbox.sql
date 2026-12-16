CREATE TABLE trade.outbox (
    event_id UUID PRIMARY KEY,
    purchase_id UUID NOT NULL REFERENCES trade.purchase,
    event_type TEXT NOT NULL CHECK (event_type = 'AWAITING_PAYMENT'),
    sequence_no BIGINT NOT NULL CHECK (sequence_no > 0),
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (purchase_id, event_type),
    UNIQUE (purchase_id, sequence_no)
);

CREATE TABLE trade.work (
    purchase_id UUID NOT NULL REFERENCES trade.purchase,
    kind TEXT NOT NULL CHECK (kind IN ('DUE', 'PUBLISH')),
    due_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (purchase_id, kind)
);

-- Carry over outstanding checks without generating retrospective notifications.
INSERT INTO trade.work (purchase_id, kind, due_at)
SELECT id, 'DUE', expires_at FROM trade.purchase WHERE phase = 'AWAITING_PAYMENT';

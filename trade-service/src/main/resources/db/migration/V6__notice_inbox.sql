CREATE TABLE trade.inbox (
    responsibility TEXT NOT NULL,
    event_id UUID NOT NULL,
    purchase_id UUID NOT NULL,
    sequence_no BIGINT NOT NULL CHECK (sequence_no > 0),
    payload TEXT NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (responsibility, event_id),
    UNIQUE (responsibility, purchase_id, sequence_no)
);

CREATE TABLE trade.notice (
    purchase_id UUID PRIMARY KEY,
    event_id UUID NOT NULL UNIQUE,
    sequence_no BIGINT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE trade.isolated (
    topic TEXT NOT NULL,
    partition_no INTEGER NOT NULL,
    offset_no BIGINT NOT NULL,
    message_key TEXT,
    payload TEXT,
    reason TEXT NOT NULL,
    isolated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    resolved_at TIMESTAMPTZ,
    PRIMARY KEY (topic, partition_no, offset_no)
);

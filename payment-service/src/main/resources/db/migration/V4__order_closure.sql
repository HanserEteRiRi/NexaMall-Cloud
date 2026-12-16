ALTER TABLE payment.orders DROP CONSTRAINT orders_status_check,
    ADD CONSTRAINT orders_status_check CHECK (status IN ('OPEN', 'CLOSING', 'PAID', 'CLOSED'));
ALTER TABLE payment.outbox DROP CONSTRAINT outbox_event_type_check,
    ADD CONSTRAINT outbox_event_type_check CHECK (event_type IN ('PAID','CLOSED'));
DROP INDEX payment.one_paid_result;
CREATE UNIQUE INDEX one_order_result ON payment.outbox (purchase_id)
    WHERE event_type IN ('PAID','CLOSED');

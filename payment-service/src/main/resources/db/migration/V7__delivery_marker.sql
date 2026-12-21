-- Nullable compatibility marker. No business state depends on this column.
ALTER TABLE payment.orders ADD COLUMN delivery_marker integer;

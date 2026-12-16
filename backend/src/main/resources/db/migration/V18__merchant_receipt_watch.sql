-- Bound the receipt monitor to recent captures. For a large existing table, prebuild the identical
-- index concurrently outside Flyway as described in docs/operations.md before upgrading.
CREATE INDEX IF NOT EXISTS idx_payment_receipt_watch ON order_payments (captured_at, order_id);

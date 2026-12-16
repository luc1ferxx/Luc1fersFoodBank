-- The deadline the inbox announced, fixed at receipt. Historical staffing and the
-- timeout configured then cannot be inferred from today's merchant accounts.
ALTER TABLE merchant_orders ADD COLUMN accept_by TIMESTAMP;

-- NULL is normal submission. A number means that the outcome is unknown and the next operation
-- must be a lookup, even after the last submission. Keep the public refund status values unchanged.
ALTER TABLE refunds ADD COLUMN reconciliation_attempts INTEGER;
ALTER TABLE refunds ADD CONSTRAINT chk_refund_reconciliation
    CHECK (reconciliation_attempts IS NULL OR
           (reconciliation_attempts >= 0 AND status IN ('PENDING', 'PROCESSING')));

-- Stand-in for the external provider. No foreign keys to application data and no business transaction
-- writes this table. One credit per key and, as with refunds.uq_refund_order, one per captured payment.
CREATE TABLE simulated_refund_ledger
(
    gateway_key        TEXT PRIMARY KEY,
    order_id           BIGINT          NOT NULL,
    payment_reference  TEXT            NOT NULL UNIQUE,
    amount             NUMERIC(12,2)   NOT NULL CHECK (amount > 0),
    currency           CHAR(3)         NOT NULL,
    provider_reference TEXT            NOT NULL UNIQUE,
    credited_at        TIMESTAMP       NOT NULL
);

-- Previous successful simulations already issued stable references.
INSERT INTO simulated_refund_ledger
    (gateway_key, order_id, payment_reference, amount, currency, provider_reference, credited_at)
SELECT gateway_key, order_id, payment_reference, amount, currency, provider_reference, succeeded_at
FROM refunds WHERE status = 'SUCCEEDED';

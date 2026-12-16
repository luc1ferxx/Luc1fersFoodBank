-- Historical reconciliation on the primary. Review outstanding captures before replaying any event.
-- Unlike the periodic fifteen-minute sample this read can scan the entire payment history. Like it, it leaves out
-- the last 60 seconds of captures, whose receipts can still be late (a consumer group takeover) rather than lost.
SELECT p.order_id, p.captured_at
FROM order_payments p
WHERE p.captured_at < (CURRENT_TIMESTAMP AT TIME ZONE 'UTC') - INTERVAL '60 seconds'
  AND NOT EXISTS (SELECT 1 FROM merchant_orders m WHERE m.order_id = p.order_id AND m.paid_at IS NOT NULL)
ORDER BY p.captured_at, p.order_id;

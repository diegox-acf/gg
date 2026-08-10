-- Admin cancellation of a CONFIRMED order: refund + stock return (ADR-023).

ALTER TABLE orders DROP CONSTRAINT orders_status_check;
ALTER TABLE orders ADD CONSTRAINT orders_status_check
    CHECK (status IN ('PENDING','RESERVING','PAYING','CONFIRMED','FAILED','REFUNDING','CANCELLED'));

ALTER TABLE orders ADD COLUMN refund_id           VARCHAR(100);
ALTER TABLE orders ADD COLUMN cancelled_at        TIMESTAMPTZ;
ALTER TABLE orders ADD COLUMN cancellation_reason VARCHAR(500);
ALTER TABLE orders ADD COLUMN cancelled_by        VARCHAR(255);

-- The recovery worker's work set. REFUNDING must stay in it (its webhook can be missed),
-- CANCELLED must drop out of it.
DROP INDEX idx_orders_status_created;
CREATE INDEX idx_orders_status_created ON orders (created_at)
    WHERE status NOT IN ('CONFIRMED', 'FAILED', 'CANCELLED');

-- Refund webhooks identify the order by PaymentIntent, not by metadata.
CREATE INDEX idx_orders_payment_intent ON orders (payment_intent_id);

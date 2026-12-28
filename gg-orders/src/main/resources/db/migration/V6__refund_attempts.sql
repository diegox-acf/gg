-- Per-attempt Stripe refund idempotency key (ADR-023). Without this, a retried cancellation
-- after a failed refund reuses the same key as the original failed attempt and Stripe replays
-- the failure from its 24h idempotency cache instead of trying again.
ALTER TABLE orders ADD COLUMN refund_attempts INT NOT NULL DEFAULT 0;

-- Why a refund failed after Stripe had first reported it as done (ADR-028). The order stays
-- CANCELLED, so this is what says the customer still has to be paid back. Null everywhere else.
ALTER TABLE orders ADD COLUMN refund_failure VARCHAR(255);

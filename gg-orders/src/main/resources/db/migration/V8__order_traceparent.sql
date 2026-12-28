-- The checkout and refund sagas pause until Stripe calls back in a request with its own trace.
-- Keeping the W3C traceparent of the request that started the saga lets the rest of it continue
-- that trace (ADR-025). Null on older orders: those finish in the caller's trace, as before.
ALTER TABLE orders ADD COLUMN traceparent VARCHAR(55);

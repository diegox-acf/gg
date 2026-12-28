-- Cancellation compensation (ADR-023): a COMMITTED reservation can be RETURNED,
-- putting the stock back in the pool. Kept distinct from RELEASED so "never captured"
-- and "captured then given back" stay distinguishable in reservation history.
ALTER TABLE reservations DROP CONSTRAINT IF EXISTS reservations_status_check;
ALTER TABLE reservations ADD CONSTRAINT reservations_status_check
    CHECK (status IN ('RESERVED','COMMITTED','RELEASED','EXPIRED','RETURNED'));

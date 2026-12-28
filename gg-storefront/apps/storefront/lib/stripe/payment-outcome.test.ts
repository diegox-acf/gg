import assert from "node:assert/strict";
import { test } from "node:test";
import { outcomeOfPaymentError } from "./payment-outcome.ts";

test("a declined card ends the payment", () => {
  const error = { type: "card_error", payment_intent: { status: "requires_payment_method" } };
  assert.equal(outcomeOfPaymentError(error), "ended");
});

test("failed 3D Secure, or a payment Orders already closed, ends it too", () => {
  for (const status of ["requires_payment_method", "canceled"]) {
    const error = { type: "invalid_request_error", payment_intent: { status } };
    assert.equal(outcomeOfPaymentError(error), "ended");
  }
});

test("an incomplete form or a dropped connection can be sent again", () => {
  for (const type of ["validation_error", "api_connection_error", "api_error"]) {
    assert.equal(outcomeOfPaymentError({ type }), "editable");
  }
});

test("an error about a payment that went through is not a failure", () => {
  for (const status of ["succeeded", "processing"]) {
    const error = { type: "invalid_request_error", payment_intent: { status } };
    assert.equal(outcomeOfPaymentError(error), "paid");
  }
});

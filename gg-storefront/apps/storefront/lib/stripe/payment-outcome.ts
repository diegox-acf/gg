/** The parts of a Stripe.js error that say what happened to the payment. */
type PaymentError = {
  type: string;
  payment_intent?: { status: string };
};

/**
 * - `paid`: the payment went through (or is about to) despite the error.
 * - `ended`: Orders closes a payment once a card is declined (ADR-027), so trying again needs a
 *   new order.
 * - `editable`: nothing was charged or declined; the same form can be sent again.
 */
export type PaymentOutcome = "paid" | "ended" | "editable";

export function outcomeOfPaymentError(error: PaymentError): PaymentOutcome {
  const status = error.payment_intent?.status;
  // A retry after a dropped connection can find that the first attempt worked.
  if (status === "succeeded" || status === "processing") return "paid";
  // card_error: declined. invalid_request_error: failed 3D Secure, or the payment is closed.
  if (error.type === "card_error" || error.type === "invalid_request_error") return "ended";
  return "editable";
}

"use client";

import { useState } from "react";
import { useRouter } from "next/navigation";
import { Lock } from "lucide-react";
import {
  Elements,
  PaymentElement,
  useElements,
  useStripe,
} from "@stripe/react-stripe-js";
import { Button } from "@gg/ui";
import { getStripe, stripeAppearance } from "@/lib/stripe/client";
import { outcomeOfPaymentError } from "@/lib/stripe/payment-outcome";
import { useCart } from "@/components/cart/cart-provider";
import { useOrderStore } from "@/lib/order/order-store";
import { formatPrice } from "@/lib/mock-data";

const stripePromise = getStripe();

export type PendingOrder = {
  orderId: number;
  orderNumber: string;
  clientSecret: string;
  totalCents: number;
  itemCount: number;
  email: string;
};

type PaymentStepProps = {
  order: PendingOrder;
  onBack: () => void;
  onRetry: () => void;
  retrying: boolean;
  retryError: string | null;
};

/**
 * Payment step: mounts Stripe Elements against the PaymentIntent created by the saga and confirms
 * the card in the browser (ADR-021). On success the order is stashed for the confirmation page,
 * the cart is cleared, and we navigate; the webhook drives the order to CONFIRMED meanwhile.
 * A decline ends the order (ADR-027), so `onRetry` starts a new one for the next card.
 */
export function StripePaymentStep({
  order,
  onBack,
  onRetry,
  retrying,
  retryError,
}: PaymentStepProps) {
  return (
    // Elements can't switch to another payment, so a new order remounts it (and the form's state).
    <Elements
      key={order.clientSecret}
      stripe={stripePromise}
      options={{ clientSecret: order.clientSecret, appearance: stripeAppearance }}
    >
      <PaymentForm
        order={order}
        onBack={onBack}
        onRetry={onRetry}
        retrying={retrying}
        retryError={retryError}
      />
    </Elements>
  );
}

function PaymentForm({ order, onBack, onRetry, retrying, retryError }: PaymentStepProps) {
  const stripe = useStripe();
  const elements = useElements();
  const router = useRouter();
  const { clearCart } = useCart();
  const setLastOrder = useOrderStore((s) => s.setLastOrder);

  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [ended, setEnded] = useState(false);

  async function handlePay() {
    if (!stripe || !elements) return; // Stripe.js still loading
    setSubmitting(true);
    setError(null);

    // Confirm the card. redirect: "if_required" keeps card payments on-page (no return_url hop).
    const { error: confirmError } = await stripe.confirmPayment({
      elements,
      redirect: "if_required",
    });

    const outcome = confirmError ? outcomeOfPaymentError(confirmError) : "paid";
    if (outcome !== "paid") {
      // Stripe's card messages are written for customers; its request errors are not.
      const message = confirmError?.type === "invalid_request_error" ? null : confirmError?.message;
      setError(message ?? "Your payment could not be completed.");
      setEnded(outcome === "ended");
      setSubmitting(false);
      return;
    }

    // Payment accepted by Stripe. Record it for the confirmation page (which polls for the
    // terminal status), clear the cart, and go.
    setLastOrder({
      id: order.orderId,
      number: order.orderNumber,
      placedAt: new Date().toISOString(),
      itemCount: order.itemCount,
      totalCents: order.totalCents,
      email: order.email,
    });
    await clearCart();
    router.push("/checkout/confirmation");
  }

  return (
    <>
      <div className="clip-cyber-sm border border-border bg-elevated p-5">
        <p className="mb-4 flex items-center gap-2 font-display text-[9px] uppercase tracking-[0.15em] text-primary">
          <Lock size={11} /> Secure Payment · Test Mode
        </p>
        {!ended && <PaymentElement options={{ layout: "tabs" }} />}
        {error && (
          <p className={`${ended ? "" : "mt-4 "}font-body text-[12px] text-danger`} role="alert">
            {error}
          </p>
        )}
        {ended && (
          <p className="mt-2 font-body text-[13px] text-fg-2">
            You haven&apos;t been charged. Your cart is unchanged, so you can try another card.
          </p>
        )}
        {ended && retryError && (
          <p className="mt-2 font-body text-[12px] text-danger" role="alert">
            {retryError}
          </p>
        )}
      </div>

      <div className="mt-6 flex gap-3">
        <Button variant="secondary" onClick={onBack} disabled={submitting || retrying}>
          ← Back
        </Button>
        {ended ? (
          <Button
            size="lg"
            loading={retrying}
            disabled={retrying}
            onClick={onRetry}
            className="flex-1"
          >
            {retrying ? "Reserving…" : "Try Another Card"}
          </Button>
        ) : (
          <Button
            size="lg"
            loading={submitting}
            disabled={!stripe || submitting}
            onClick={handlePay}
            className="flex-1"
          >
            {submitting ? "Processing…" : `Pay · ${formatPrice(order.totalCents)}`}
          </Button>
        )}
      </div>
    </>
  );
}

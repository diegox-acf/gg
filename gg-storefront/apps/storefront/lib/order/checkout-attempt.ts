/** One try at buying a given cart. Its key makes repeated requests return the same order. */
export interface CheckoutAttempt {
  key: string;
  contents: string;
}

/** Continues the previous try, or starts a new one if the cart or the address changed. */
export function attemptFor(previous: CheckoutAttempt | null, contents: string): CheckoutAttempt {
  return previous?.contents === contents ? previous : { key: crypto.randomUUID(), contents };
}

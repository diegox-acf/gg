package gg.gaming.orders.payment;

/**
 * Stripe definitively refused to create a refund: nothing was refunded for this attempt and no
 * webhook will follow, so the order can safely go back to CONFIRMED.
 *
 * <p>Any other {@link PaymentGatewayException} from a refund call means the outcome is
 * <em>unknown</em> — after a timeout or a 5xx the refund may exist — and the order must stay in
 * REFUNDING until the webhook or the recovery worker finds out.
 */
public class RefundRejectedException extends PaymentGatewayException {
  public RefundRejectedException(String message, Throwable cause) {
    super(message, cause);
  }
}

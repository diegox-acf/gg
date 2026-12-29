package gg.gaming.orders.payment;

import com.stripe.Stripe;
import com.stripe.exception.AuthenticationException;
import com.stripe.exception.CardException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.StripeException;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Refund;
import com.stripe.net.RequestOptions;
import com.stripe.param.PaymentIntentCreateParams;
import com.stripe.param.RefundCreateParams;
import com.stripe.param.RefundListParams;
import gg.gaming.orders.config.PaymentProperties;
import jakarta.annotation.PostConstruct;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Thin Stripe adapter for the PAYING step. Creates an <strong>unconfirmed</strong> PaymentIntent
 * and returns its id + {@code client_secret}; the storefront confirms it with Stripe Elements (the
 * card never touches our backend — ADR-021). The actual outcome arrives asynchronously as a
 * webhook, which drives the order's terminal transition (ADR-020) — this call never confirms the
 * order.
 *
 * <p>Idempotent: the Stripe idempotency key {@code order-<id>-pi} means a retried create returns
 * the same PaymentIntent (same {@code client_secret}) instead of creating a second one.
 */
@Component
public class StripePaymentGateway {

  /**
   * The bits of a created PaymentIntent the saga needs: its id (persisted) and the client secret
   * (handed to the browser to confirm).
   */
  public record PaymentIntentResult(String id, String clientSecret) {}

  /** The bits of a created Refund the saga needs: its id (persisted) and current status. */
  public record RefundResult(String id, String status) {}

  private static final Logger log = LoggerFactory.getLogger(StripePaymentGateway.class);

  /** Refund metadata naming the attempt that created it, so {@link #findRefund} can match it. */
  static final String REFUND_ATTEMPT = "refund_attempt";

  private final PaymentProperties props;

  public StripePaymentGateway(PaymentProperties props) {
    this.props = props;
  }

  @PostConstruct
  void init() {
    Stripe.apiKey = props.apiKey();
  }

  /**
   * Creates an unconfirmed PaymentIntent for the order and returns its id + {@code client_secret}.
   * The browser confirms it with Stripe Elements; the outcome arrives later as a webhook. Throws
   * {@link PaymentGatewayException} when no PaymentIntent could be created (auth/network/API error)
   * — there will be no webhook, so the saga fails the order itself.
   */
  public PaymentIntentResult createPaymentIntent(
      long orderId, long amountCents, String currency, String orderNumber) {
    PaymentIntentCreateParams params =
        PaymentIntentCreateParams.builder()
            .setAmount(amountCents)
            .setCurrency(currency.toLowerCase())
            .setAutomaticPaymentMethods(
                PaymentIntentCreateParams.AutomaticPaymentMethods.builder()
                    .setEnabled(true)
                    // Card-only checkout → forbid redirect methods that need a return_url.
                    .setAllowRedirects(
                        PaymentIntentCreateParams.AutomaticPaymentMethods.AllowRedirects.NEVER)
                    .build())
            .putMetadata("order_id", Long.toString(orderId))
            .putMetadata("order_number", orderNumber)
            .build();
    RequestOptions options =
        RequestOptions.builder().setIdempotencyKey("order-" + orderId + "-pi").build();

    try {
      PaymentIntent pi = PaymentIntent.create(params, options);
      log.info("order {} PaymentIntent {} created, status={}", orderId, pi.getId(), pi.getStatus());
      return new PaymentIntentResult(pi.getId(), pi.getClientSecret());
    } catch (StripeException e) {
      throw new PaymentGatewayException("stripe createPaymentIntent failed: " + e.getMessage(), e);
    }
  }

  /**
   * Retrieves the current status of a PaymentIntent (e.g. {@code succeeded}, {@code
   * requires_payment_method}, {@code processing}, {@code canceled}). Used by the recovery worker to
   * reconcile an order stuck in PAYING when its webhook was missed. Throws {@link
   * PaymentGatewayException} on a Stripe error so the caller leaves the order untouched and
   * retries.
   */
  public String getPaymentStatus(String paymentIntentId) {
    try {
      return PaymentIntent.retrieve(paymentIntentId).getStatus();
    } catch (StripeException e) {
      throw new PaymentGatewayException(
          "stripe retrievePaymentIntent failed: " + e.getMessage(), e);
    }
  }

  /**
   * The {@code client_secret} of a PaymentIntent that already exists, for a customer who repeats
   * the checkout request (ADR-021). Throws {@link PaymentGatewayException} on a Stripe error.
   */
  public String getClientSecret(String paymentIntentId) {
    try {
      return PaymentIntent.retrieve(paymentIntentId).getClientSecret();
    } catch (StripeException e) {
      throw new PaymentGatewayException(
          "stripe retrievePaymentIntent failed: " + e.getMessage(), e);
    }
  }

  /**
   * Closes a PaymentIntent so no card can pay it any more, and returns its resulting status: {@code
   * canceled}, or whatever it already was if Stripe can't cancel it ({@code succeeded} when the
   * customer paid with another card first). Safe to repeat. Throws {@link PaymentGatewayException}
   * when the outcome is unknown.
   */
  public String cancelPayment(String paymentIntentId) {
    try {
      return PaymentIntent.retrieve(paymentIntentId).cancel().getStatus();
    } catch (InvalidRequestException e) {
      // Already canceled, or past the point where it can be: its own status says which.
      return getPaymentStatus(paymentIntentId);
    } catch (StripeException e) {
      throw new PaymentGatewayException("stripe cancelPaymentIntent failed: " + e.getMessage(), e);
    }
  }

  /**
   * Per-<em>attempt</em> idempotency key (ADR-023): a retried request for the same attempt returns
   * the same Refund rather than issuing a second one, but a genuinely new attempt (an admin retry
   * after {@code failRefund} reverted the order) gets a fresh key instead of replaying Stripe's 24h
   * idempotency cache of the original failure. {@code attempt} is {@code Order.refundAttempts},
   * incremented once per deliberately-started attempt and never on a recovery re-submit.
   */
  static String refundIdempotencyKey(long orderId, int attempt) {
    return "order-" + orderId + "-refund-" + attempt;
  }

  /**
   * Refunds a PaymentIntent in full. Idempotent via {@link #refundIdempotencyKey} for the given
   * {@code attempt}: a retried request for the same attempt returns the same Refund rather than
   * issuing a second one. Throws {@link RefundRejectedException} when Stripe refused, so no refund
   * exists; any other {@link PaymentGatewayException} means the outcome is unknown.
   */
  public RefundResult createRefund(long orderId, String paymentIntentId, int attempt) {
    RefundCreateParams params =
        RefundCreateParams.builder()
            .setPaymentIntent(paymentIntentId)
            .putMetadata("order_id", Long.toString(orderId))
            .putMetadata(REFUND_ATTEMPT, Integer.toString(attempt))
            .build();
    RequestOptions options =
        RequestOptions.builder().setIdempotencyKey(refundIdempotencyKey(orderId, attempt)).build();
    try {
      Refund refund = Refund.create(params, options);
      log.info(
          "order {} refund {} created, status={}", orderId, refund.getId(), refund.getStatus());
      return new RefundResult(refund.getId(), refund.getStatus());
    } catch (StripeException e) {
      throw refundFailure(e);
    }
  }

  /**
   * Sorts a failed refund request into "Stripe refused" and "unknown". Only errors that prove the
   * refund was not created count as refused. Everything else — connection errors, 5xx, a 409 for a
   * request still in flight, and rate limits (which can hide an earlier timed-out try, since the
   * SDK retries) — is unknown.
   */
  static PaymentGatewayException refundFailure(StripeException e) {
    String message = "stripe createRefund failed: " + e.getMessage();
    boolean refused =
        e instanceof InvalidRequestException
            || e instanceof AuthenticationException
            || e instanceof CardException;
    return refused
        ? new RefundRejectedException(message, e)
        : new PaymentGatewayException(message, e);
  }

  /**
   * Looks up the refund a given attempt created, if any. Recovery asks this before re-submitting,
   * because the idempotency key alone can't settle an unknown outcome: Stripe replays a stored 500
   * for the same key, and may drop the key after 24h.
   */
  public Optional<RefundResult> findRefund(String paymentIntentId, int attempt) {
    RefundListParams params =
        RefundListParams.builder().setPaymentIntent(paymentIntentId).setLimit(100L).build();
    try {
      return refundForAttempt(Refund.list(params).getData(), attempt);
    } catch (StripeException e) {
      throw new PaymentGatewayException("stripe listRefunds failed: " + e.getMessage(), e);
    }
  }

  /** Matches on the attempt so an earlier, failed attempt is never mistaken for this one. */
  static Optional<RefundResult> refundForAttempt(List<Refund> refunds, int attempt) {
    String wanted = Integer.toString(attempt);
    return refunds.stream()
        .filter(
            r -> {
              Map<String, String> metadata = r.getMetadata();
              return metadata != null && wanted.equals(metadata.get(REFUND_ATTEMPT));
            })
        .findFirst()
        .map(r -> new RefundResult(r.getId(), r.getStatus()));
  }

  /**
   * Current status of a Refund ({@code succeeded}, {@code pending}, {@code failed}, {@code
   * canceled}). Used by the recovery worker to reconcile an order stuck in REFUNDING.
   */
  public String getRefundStatus(String refundId) {
    try {
      return Refund.retrieve(refundId).getStatus();
    } catch (StripeException e) {
      throw new PaymentGatewayException("stripe retrieveRefund failed: " + e.getMessage(), e);
    }
  }
}

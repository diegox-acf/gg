package gg.gaming.orders.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.model.Event;
import com.stripe.net.Webhook;
import gg.gaming.orders.config.PaymentProperties;
import gg.gaming.orders.order.Order;
import gg.gaming.orders.order.OrderRepository;
import gg.gaming.orders.saga.CancellationService;
import gg.gaming.orders.saga.SagaOrchestrator;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/**
 * Handles verified Stripe webhooks, driving the checkout saga's terminal transition (ADR-020) and
 * the compensating refund saga's (ADR-023). Idempotent by two independent guards: the {@code
 * payment_events.stripe_event_id} UNIQUE constraint records each event at most once, and the
 * downstream transitions ({@link SagaOrchestrator}, {@link CancellationService}) are themselves
 * no-ops once terminal — so a redelivery never double-confirms.
 *
 * <p>Order of operations is <em>process-then-record</em>: the idempotent downstream call runs
 * first, then the audit row is written. If a crash happens between them, Stripe redelivers and the
 * call safely re-runs; the constraint still prevents a duplicate audit row.
 *
 * <p>The fields we need ({@code id}, {@code metadata.order_id}, decline {@code code}, {@code
 * payment_intent}, refund {@code status}) are read from the <strong>raw event JSON</strong>, not
 * the typed {@code getDataObjectDeserializer} — those fields are stable across Stripe API versions,
 * so this stays correct regardless of the account's webhook API version (which can lag the SDK's
 * pinned version).
 */
@Service
public class PaymentWebhookService {

  private static final Logger log = LoggerFactory.getLogger(PaymentWebhookService.class);

  private static final String EVENT_SUCCEEDED = "payment_intent.succeeded";
  private static final String EVENT_FAILED = "payment_intent.payment_failed";
  private static final String EVENT_REFUNDED = "charge.refunded";

  /** Events whose object is the Refund itself, so they state the refund's real status. */
  private static final Set<String> REFUND_EVENTS =
      Set.of("refund.created", "refund.updated", "refund.failed", "charge.refund.updated");

  private final PaymentProperties props;
  private final PaymentEventRepository events;
  private final SagaOrchestrator saga;
  private final CancellationService cancellation;
  private final OrderRepository orders;
  private final ObjectMapper objectMapper;

  public PaymentWebhookService(
      PaymentProperties props,
      PaymentEventRepository events,
      SagaOrchestrator saga,
      CancellationService cancellation,
      OrderRepository orders,
      ObjectMapper objectMapper) {
    this.props = props;
    this.events = events;
    this.saga = saga;
    this.cancellation = cancellation;
    this.orders = orders;
    this.objectMapper = objectMapper;
  }

  /**
   * Verifies the signature and processes the event. Throws {@link WebhookVerificationException} on
   * a bad signature (→ 400); all verified events are acknowledged (→ 200), including types we
   * ignore.
   */
  public void handle(String payload, String signatureHeader) {
    Event event;
    try {
      event = Webhook.constructEvent(payload, signatureHeader, props.webhookSecret());
    } catch (SignatureVerificationException e) {
      throw new WebhookVerificationException("invalid Stripe signature", e);
    }

    String type = event.getType();
    boolean isRefundEvent = EVENT_REFUNDED.equals(type) || REFUND_EVENTS.contains(type);
    if (!EVENT_SUCCEEDED.equals(type) && !EVENT_FAILED.equals(type) && !isRefundEvent) {
      log.debug("ignoring webhook {} of type {}", event.getId(), type);
      return;
    }

    if (events.existsByStripeEventId(event.getId())) {
      log.info("webhook {} already processed — no-op", event.getId());
      return;
    }

    if (isRefundEvent) {
      handleRefund(payload, event, type);
      return;
    }

    JsonNode intent = dataObject(payload, event.getId());
    long orderId = orderIdOf(intent, event.getId());

    if (EVENT_SUCCEEDED.equals(type)) {
      saga.confirmPayment(orderId);
    } else {
      saga.failPayment(orderId, intent.path("id").asText(), declineReason(intent));
    }

    record(orderId, event, payload);
  }

  /**
   * Refund events carry a Charge or Refund in {@code data.object}, not a PaymentIntent. Both expose
   * {@code payment_intent}, so the order is resolved by that.
   */
  private void handleRefund(String payload, Event event, String type) {
    JsonNode object = dataObject(payload, event.getId());
    String paymentIntentId = object.path("payment_intent").asText(null);
    if (paymentIntentId == null || paymentIntentId.isBlank()) {
      log.warn("refund webhook {} has no payment_intent — ignoring", event.getId());
      return;
    }

    Optional<Order> order = orders.findByPaymentIntentId(paymentIntentId);
    if (order.isEmpty()) {
      // Not one of ours (or a test-mode leftover). Acknowledge so Stripe stops retrying.
      log.warn(
          "refund webhook {} references unknown PaymentIntent {}", event.getId(), paymentIntentId);
      return;
    }
    long orderId = order.get().getId();

    // charge.refunded fires when a refund is *created*, which can itself be "pending" — it does
    // NOT mean the refund succeeded, and the Charge's own status is about the charge. Older API
    // versions nest the refund that triggered the event as refunds.data[0]; since 2022-11-15 it is
    // absent, so the event tells us nothing and the refund.* events decide.
    JsonNode refund =
        EVENT_REFUNDED.equals(type) ? object.path("refunds").path("data").path(0) : object;

    // One failure can arrive as several events. A late one from an earlier attempt must not undo
    // the attempt now in progress. Refunds made outside the console carry no attempt.
    String attempt = refund.path("metadata").path(StripePaymentGateway.REFUND_ATTEMPT).asText("");
    int currentAttempt = order.get().getRefundAttempts();
    if (!attempt.isEmpty() && !attempt.equals(Integer.toString(currentAttempt))) {
      log.info(
          "refund webhook {} is for attempt {} of order {}, now on {} — ignoring",
          event.getId(),
          attempt,
          orderId,
          currentAttempt);
      return;
    }

    String status = refund.path("status").asText("");
    switch (status) {
      case "succeeded" -> cancellation.confirmRefund(orderId, refund.path("id").asText(null));
      case "failed", "canceled" ->
          cancellation.failRefund(
              orderId, refund.path("id").asText(null), refundFailureReason(status, refund));
      default -> {
        log.info("refund webhook {} status={} — no transition", event.getId(), status);
        return; // don't record: a later terminal update carries a different event id anyway
      }
    }
    record(orderId, event, payload);
  }

  private void record(long orderId, Event event, String payload) {
    try {
      events.save(new PaymentEvent(orderId, event.getId(), event.getType(), payload));
    } catch (DataIntegrityViolationException concurrentDuplicate) {
      // A concurrent redelivery won the UNIQUE race; the saga already ran idempotently. Benign.
      log.info("webhook {} recorded concurrently — ignoring duplicate", event.getId());
    }
  }

  /** The {@code data.object} (a PaymentIntent, Charge, or Refund) of the raw event JSON. */
  private JsonNode dataObject(String payload, String eventId) {
    try {
      JsonNode object = objectMapper.readTree(payload).path("data").path("object");
      if (object.isMissingNode() || !object.hasNonNull("id")) {
        throw new IllegalStateException("event " + eventId + " has no data.object");
      }
      return object;
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new IllegalStateException("event " + eventId + " payload is not valid JSON", e);
    }
  }

  private static long orderIdOf(JsonNode intent, String eventId) {
    JsonNode orderId = intent.path("metadata").path("order_id");
    if (orderId.isMissingNode() || orderId.isNull()) {
      throw new IllegalStateException(
          "PaymentIntent "
              + intent.path("id").asText()
              + " (event "
              + eventId
              + ") has no order_id");
    }
    return orderId.asLong();
  }

  private static String refundFailureReason(String status, JsonNode refund) {
    String cause = refund.path("failure_reason").asText("");
    return cause.isEmpty() ? "refund_" + status : "refund_" + status + ":" + cause;
  }

  private static String declineReason(JsonNode intent) {
    JsonNode code = intent.path("last_payment_error").path("code");
    return code.isMissingNode() || code.isNull()
        ? "payment_failed"
        : "payment_failed:" + code.asText();
  }
}

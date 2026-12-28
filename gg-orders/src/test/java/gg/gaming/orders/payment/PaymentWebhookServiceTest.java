package gg.gaming.orders.payment;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import gg.gaming.orders.config.PaymentProperties;
import gg.gaming.orders.order.Order;
import gg.gaming.orders.order.OrderRepository;
import gg.gaming.orders.saga.CancellationService;
import gg.gaming.orders.saga.SagaOrchestrator;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Signature-verification and dispatch behaviour of the webhook handler with collaborators mocked.
 * The succeeded/failed → saga mapping needs a full Stripe-shaped, deserializable event and is
 * covered live via the Stripe CLI (see ADR-020 / Milestone D2 verification).
 */
class PaymentWebhookServiceTest {

  private static final String SECRET = "whsec_test_secret";
  private static final String REFUND_ID = "re_3NG8Du2eZvKYlo2C0Iz3xHNK";

  private static final String DECLINED =
      """
      {"id": "evt_d", "object": "event", "type": "payment_intent.payment_failed", "data": {"object":
        {"id": "pi_abc", "object": "payment_intent", "status": "requires_payment_method",
         "metadata": {"order_id": "99"}, "last_payment_error": {"code": "card_declined"}}}}
      """;

  private PaymentEventRepository events;
  private SagaOrchestrator saga;
  private CancellationService cancellation;
  private OrderRepository orders;
  private PaymentWebhookService service;

  @BeforeEach
  void setUp() {
    events = mock(PaymentEventRepository.class);
    saga = mock(SagaOrchestrator.class);
    cancellation = mock(CancellationService.class);
    orders = mock(OrderRepository.class);
    service =
        new PaymentWebhookService(
            new PaymentProperties("sk_test", SECRET),
            events,
            saga,
            cancellation,
            orders,
            new com.fasterxml.jackson.databind.ObjectMapper());
  }

  @Test
  void rejectsPayloadWithInvalidSignature() {
    String payload = "{\"id\":\"evt_1\",\"type\":\"payment_intent.succeeded\"}";
    String badHeader = "t=" + (System.currentTimeMillis() / 1000) + ",v1=deadbeef";

    assertThatThrownBy(() -> service.handle(payload, badHeader))
        .isInstanceOf(WebhookVerificationException.class);
    verifyNoInteractions(saga, events, cancellation);
  }

  @Test
  void ignoresUnhandledEventType_withoutTouchingSagaOrRepo() {
    String payload =
        "{\"id\":\"evt_2\",\"object\":\"event\",\"type\":\"customer.created\",\"data\":{\"object\":{}}}";

    service.handle(payload, validSignature(payload));

    verifyNoInteractions(saga, events, cancellation);
  }

  @Test
  void aDeclineFailsTheOrderAndNamesThePaymentToClose() {
    service.handle(DECLINED, validSignature(DECLINED));

    verify(saga).failPayment(99L, "pi_abc", "payment_failed:card_declined");
    verify(events).save(any());
  }

  @Test
  void aDeclineThatCouldNotBeSettledIsNotRecorded_soItsRedeliveryIsProcessed() {
    doThrow(new PaymentGatewayException("stripe down", null))
        .when(saga)
        .failPayment(anyLong(), any(), any());

    assertThatThrownBy(() -> service.handle(DECLINED, validSignature(DECLINED)))
        .isInstanceOf(PaymentGatewayException.class);

    verify(events, never()).save(any());
  }

  @Test
  void aChargeRefundedWebhookConfirmsTheRefund() {
    givenOrder(99L, "pi_abc");
    String payload = chargeRefundedPayload("evt_1", "pi_abc");

    service.handle(payload, validSignature(payload));

    verify(cancellation).confirmRefund(eq(99L), startsWith("re_"));
    verify(events).save(any()); // process-then-record: the audit row is written too
  }

  @Test
  void aChargeRefundedWithAPendingNestedRefundDoesNothing() {
    givenOrder(99L, "pi_abc");
    // charge.refunded fires when the refund is *created*, not necessarily settled — the Charge's
    // own top-level status is "succeeded" (the charge itself succeeded), but the nested refund
    // that triggered this event is still "pending". Trusting the Charge status here is the trap:
    // it would prematurely CANCEL the order and return stock before the refund actually completes.
    String payload = chargeRefundedPayload("evt_1b", "pi_abc", "pending");

    service.handle(payload, validSignature(payload));

    verifyNoInteractions(cancellation);
    verify(events, never()).save(any());
  }

  @Test
  void aChargeRefundedWithoutARefundStatusDoesNotAssumeSuccess() {
    givenOrder(99L, "pi_abc");
    // Since API version 2022-11-15 a Charge no longer includes its refunds, so this event says
    // that a refund exists but not whether it succeeded. The refund.* events carry the status.
    String payload =
        """
        {"id": "evt_1c", "object": "event", "type": "charge.refunded", "data": {"object":
          {"id": "ch_1", "object": "charge", "payment_intent": "pi_abc", "refunded": true,
           "status": "succeeded"}}}
        """;

    service.handle(payload, validSignature(payload));

    verifyNoInteractions(cancellation);
    verify(events, never()).save(any());
  }

  @ParameterizedTest
  @ValueSource(strings = {"refund.created", "refund.updated", "charge.refund.updated"})
  void aSucceededRefundEventConfirmsTheRefund(String type) {
    givenOrder(99L, "pi_abc");
    String payload = refundPayload("evt_4", type, "pi_abc", "succeeded", "{}");

    service.handle(payload, validSignature(payload));

    verify(cancellation).confirmRefund(eq(99L), startsWith("re_"));
    verify(events).save(any());
  }

  @Test
  void aRefundFailedEventFailsTheRefund() {
    givenOrder(99L, "pi_abc");
    String payload =
        refundPayload("evt_5", "refund.failed", "pi_abc", "failed", "{}")
            .replace(
                "\"receipt_number\": null", "\"failure_reason\": \"expired_or_canceled_card\"");

    service.handle(payload, validSignature(payload));

    verify(cancellation).failRefund(99L, REFUND_ID, "refund_failed:expired_or_canceled_card");
  }

  @Test
  void anEventFromAnEarlierRefundAttemptIsIgnored() {
    Order order = givenOrder(99L, "pi_abc");
    when(order.getRefundAttempts()).thenReturn(2);
    String stale =
        refundPayload("evt_6", "refund.failed", "pi_abc", "failed", "{\"refund_attempt\":\"1\"}");
    String current =
        refundPayload(
            "evt_7", "refund.updated", "pi_abc", "succeeded", "{\"refund_attempt\":\"2\"}");

    service.handle(stale, validSignature(stale));
    verifyNoInteractions(cancellation); // attempt 1's failure must not undo attempt 2

    service.handle(current, validSignature(current));
    verify(cancellation).confirmRefund(eq(99L), startsWith("re_"));
  }

  @Test
  void aFailedRefundUpdateFailsTheRefund() {
    givenOrder(99L, "pi_abc");
    String payload = refundUpdatedPayload("evt_2", "pi_abc", "failed");

    service.handle(payload, validSignature(payload));

    verify(cancellation).failRefund(99L, REFUND_ID, "refund_failed");
  }

  @Test
  void aPendingRefundUpdateDoesNothing() {
    givenOrder(99L, "pi_abc");
    String payload = refundUpdatedPayload("evt_3", "pi_abc", "pending");

    service.handle(payload, validSignature(payload));

    verifyNoInteractions(cancellation);
    verify(events, never()).save(any()); // a later terminal update carries a different event id
  }

  @Test
  void aDuplicateRefundWebhookIsANoOp() {
    givenOrder(99L, "pi_abc");
    when(events.existsByStripeEventId("evt_1")).thenReturn(true);

    String payload = chargeRefundedPayload("evt_1", "pi_abc");
    service.handle(payload, validSignature(payload));

    verifyNoInteractions(cancellation);
  }

  @Test
  void aRefundForAnUnknownPaymentIntentIsIgnoredNotThrown() {
    String payload = chargeRefundedPayload("evt_9", "pi_unknown");

    service.handle(payload, validSignature(payload)); // must not throw — Stripe would retry forever

    verifyNoInteractions(cancellation);
  }

  @Test
  void aRefundWithNoPaymentIntentIsIgnoredNotThrown() {
    // A legacy/non-PaymentIntent charge in a shared test-mode account carries no payment_intent —
    // must be acknowledged (not thrown), same as an unknown PaymentIntent.
    String payload = chargeRefundedPayloadWithNullPaymentIntent("evt_10");

    service.handle(payload, validSignature(payload));

    verifyNoInteractions(cancellation);
    verify(events, never()).save(any());
  }

  /** Stubs {@code orders.findByPaymentIntentId} to resolve the given PaymentIntent to an order. */
  private Order givenOrder(long orderId, String paymentIntentId) {
    Order order = mock(Order.class);
    when(order.getId()).thenReturn(orderId);
    when(orders.findByPaymentIntentId(paymentIntentId)).thenReturn(Optional.of(order));
    return order;
  }

  /**
   * A {@code charge.refunded} event payload, modeled on Stripe's documented shape: {@code
   * data.object} is a Charge, carrying {@code payment_intent} and a nested {@code refunds} list
   * whose first entry's {@code status} is "succeeded".
   */
  private static String chargeRefundedPayload(String eventId, String paymentIntentId) {
    return chargeRefundedPayload(eventId, paymentIntentId, "succeeded");
  }

  /**
   * As {@link #chargeRefundedPayload(String, String)}, but with the nested refund's {@code status}
   * parameterized — {@code charge.refunded} fires when a refund is *created*, so that nested status
   * is not always "succeeded" (e.g. still "pending" for some payment methods).
   */
  private static String chargeRefundedPayload(
      String eventId, String paymentIntentId, String nestedRefundStatus) {
    return """
        {
          "id": "%s",
          "object": "event",
          "api_version": "2024-06-20",
          "created": 1685904451,
          "type": "charge.refunded",
          "livemode": false,
          "pending_webhooks": 1,
          "data": {
            "object": {
              "id": "ch_3NG8Du2eZvKYlo2C0zvOTQyU",
              "object": "charge",
              "amount": 2000,
              "amount_captured": 2000,
              "amount_refunded": 2000,
              "currency": "usd",
              "payment_intent": "%s",
              "refunded": true,
              "status": "succeeded",
              "refunds": {
                "object": "list",
                "data": [
                  {
                    "id": "re_3NG8Du2eZvKYlo2C0Iz3xHNK",
                    "object": "refund",
                    "amount": 2000,
                    "charge": "ch_3NG8Du2eZvKYlo2C0zvOTQyU",
                    "currency": "usd",
                    "payment_intent": "%s",
                    "reason": null,
                    "status": "%s"
                  }
                ],
                "has_more": false,
                "total_count": 1,
                "url": "/v1/charges/ch_3NG8Du2eZvKYlo2C0zvOTQyU/refunds"
              }
            }
          }
        }
        """
        .formatted(eventId, paymentIntentId, paymentIntentId, nestedRefundStatus);
  }

  /**
   * A {@code charge.refunded} payload for a Charge with no {@code payment_intent} at all (a
   * legacy/non-PaymentIntent charge) — {@code payment_intent} is {@code null}, not merely absent.
   */
  private static String chargeRefundedPayloadWithNullPaymentIntent(String eventId) {
    return """
        {
          "id": "%s",
          "object": "event",
          "api_version": "2024-06-20",
          "created": 1685904451,
          "type": "charge.refunded",
          "livemode": false,
          "pending_webhooks": 1,
          "data": {
            "object": {
              "id": "ch_legacyNoPaymentIntent",
              "object": "charge",
              "amount": 2000,
              "amount_captured": 2000,
              "amount_refunded": 2000,
              "currency": "usd",
              "payment_intent": null,
              "refunded": true,
              "status": "succeeded",
              "refunds": {
                "object": "list",
                "data": [
                  {
                    "id": "re_legacyNoPaymentIntent",
                    "object": "refund",
                    "amount": 2000,
                    "charge": "ch_legacyNoPaymentIntent",
                    "currency": "usd",
                    "payment_intent": null,
                    "reason": null,
                    "status": "succeeded"
                  }
                ],
                "has_more": false,
                "total_count": 1,
                "url": "/v1/charges/ch_legacyNoPaymentIntent/refunds"
              }
            }
          }
        }
        """
        .formatted(eventId);
  }

  /**
   * A {@code charge.refund.updated} event payload, modeled on Stripe's documented shape: {@code
   * data.object} is a Refund, carrying {@code payment_intent} and a {@code status}.
   */
  private static String refundUpdatedPayload(
      String eventId, String paymentIntentId, String status) {
    return refundPayload(eventId, "charge.refund.updated", paymentIntentId, status, "{}");
  }

  /** The refund.* events share {@code charge.refund.updated}'s shape: the object is a Refund. */
  private static String refundPayload(
      String eventId, String type, String paymentIntentId, String status, String metadata) {
    return """
        {
          "id": "%s",
          "object": "event",
          "api_version": "2024-06-20",
          "created": 1685904451,
          "type": "%s",
          "livemode": false,
          "pending_webhooks": 1,
          "data": {
            "object": {
              "id": "re_3NG8Du2eZvKYlo2C0Iz3xHNK",
              "object": "refund",
              "amount": 2000,
              "balance_transaction": "txn_3NG8Du2eZvKYlo2C0abcdEFG",
              "charge": "ch_3NG8Du2eZvKYlo2C0zvOTQyU",
              "created": 1685904451,
              "currency": "usd",
              "metadata": %s,
              "payment_intent": "%s",
              "reason": null,
              "receipt_number": null,
              "status": "%s"
            }
          }
        }
        """
        .formatted(eventId, type, metadata, paymentIntentId, status);
  }

  /** Builds a valid {@code Stripe-Signature} header for the payload, as Stripe would. */
  private static String validSignature(String payload) {
    long timestamp = System.currentTimeMillis() / 1000;
    String signedPayload = timestamp + "." + payload;
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      byte[] hash = mac.doFinal(signedPayload.getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder(hash.length * 2);
      for (byte b : hash) {
        hex.append(String.format("%02x", b));
      }
      return "t=" + timestamp + ",v1=" + hex;
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}

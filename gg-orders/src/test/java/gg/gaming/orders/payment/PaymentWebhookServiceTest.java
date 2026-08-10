package gg.gaming.orders.payment;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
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

/**
 * Signature-verification and dispatch behaviour of the webhook handler with collaborators mocked.
 * The succeeded/failed → saga mapping needs a full Stripe-shaped, deserializable event and is
 * covered live via the Stripe CLI (see ADR-020 / Milestone D2 verification).
 */
class PaymentWebhookServiceTest {

  private static final String SECRET = "whsec_test_secret";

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
  void aChargeRefundedWebhookConfirmsTheRefund() {
    givenOrder(99L, "pi_abc");
    String payload = chargeRefundedPayload("evt_1", "pi_abc");

    service.handle(payload, validSignature(payload));

    verify(cancellation).confirmRefund(99L);
  }

  @Test
  void aFailedRefundUpdateFailsTheRefund() {
    givenOrder(99L, "pi_abc");
    String payload = refundUpdatedPayload("evt_2", "pi_abc", "failed");

    service.handle(payload, validSignature(payload));

    verify(cancellation).failRefund(eq(99L), anyString());
  }

  @Test
  void aPendingRefundUpdateDoesNothing() {
    givenOrder(99L, "pi_abc");
    String payload = refundUpdatedPayload("evt_3", "pi_abc", "pending");

    service.handle(payload, validSignature(payload));

    verifyNoInteractions(cancellation);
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

  /** Stubs {@code orders.findByPaymentIntentId} to resolve the given PaymentIntent to an order. */
  private void givenOrder(long orderId, String paymentIntentId) {
    Order order = mock(Order.class);
    when(order.getId()).thenReturn(orderId);
    when(orders.findByPaymentIntentId(paymentIntentId)).thenReturn(Optional.of(order));
  }

  /**
   * A {@code charge.refunded} event payload, modeled on Stripe's documented shape: {@code
   * data.object} is a Charge, carrying {@code payment_intent} and a nested {@code refunds} list.
   */
  private static String chargeRefundedPayload(String eventId, String paymentIntentId) {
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
                    "status": "succeeded"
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
        .formatted(eventId, paymentIntentId, paymentIntentId);
  }

  /**
   * A {@code charge.refund.updated} event payload, modeled on Stripe's documented shape: {@code
   * data.object} is a Refund, carrying {@code payment_intent} and a {@code status}.
   */
  private static String refundUpdatedPayload(
      String eventId, String paymentIntentId, String status) {
    return """
        {
          "id": "%s",
          "object": "event",
          "api_version": "2024-06-20",
          "created": 1685904451,
          "type": "charge.refund.updated",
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
              "metadata": {},
              "payment_intent": "%s",
              "reason": null,
              "receipt_number": null,
              "status": "%s"
            }
          }
        }
        """
        .formatted(eventId, paymentIntentId, status);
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

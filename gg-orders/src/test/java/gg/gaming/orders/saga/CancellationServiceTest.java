package gg.gaming.orders.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stripe.exception.InvalidRequestException;
import gg.gaming.orders.audit.Actor;
import gg.gaming.orders.audit.AuditEntry;
import gg.gaming.orders.audit.AuditLog;
import gg.gaming.orders.audit.AuditLogRepository;
import gg.gaming.orders.common.OrderStatus;
import gg.gaming.orders.order.Order;
import gg.gaming.orders.order.OrderRepository;
import gg.gaming.orders.outbox.OutboxEvent;
import gg.gaming.orders.outbox.OutboxRepository;
import gg.gaming.orders.payment.PaymentGatewayException;
import gg.gaming.orders.payment.RefundRejectedException;
import gg.gaming.orders.payment.StripePaymentGateway;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * State-machine behaviour of the compensating (cancellation) saga with all collaborators mocked,
 * mirroring {@link SagaOrchestratorTest}: the {@link
 * org.springframework.transaction.support.TransactionTemplate} runs its callbacks inline against a
 * mock transaction manager, so the saga's step transitions mutate the in-memory order directly.
 */
class CancellationServiceTest {

  private static final Actor ADMIN = new Actor("admin-1", "admin@example.com");
  private static final AtomicLong NEXT_ID = new AtomicLong(1);

  private OrderRepository orders;
  private OutboxRepository outbox;
  private StripePaymentGateway payments;
  private CancellationService service;
  private AuditLogRepository auditLog;

  @BeforeEach
  void setUp() {
    orders = Mockito.mock(OrderRepository.class);
    outbox = Mockito.mock(OutboxRepository.class);
    payments = Mockito.mock(StripePaymentGateway.class);
    auditLog = Mockito.mock(AuditLogRepository.class);
    PlatformTransactionManager txManager = Mockito.mock(PlatformTransactionManager.class);
    when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

    service =
        new CancellationService(
            orders, outbox, payments, new AuditLog(auditLog), new ObjectMapper(), txManager);
  }

  private Order givenOrder(OrderStatus status, String paymentIntentId) {
    Order order = new Order("GMR-2026-00001", "user-1", "key-1", "USD");
    order.setAmounts(20_000, 1_600, 999);
    long id = NEXT_ID.getAndIncrement();
    ReflectionTestUtils.setField(order, "id", id);
    order.setStatus(status);
    order.setPaymentIntentId(paymentIntentId);
    when(orders.findById(id)).thenReturn(Optional.of(order));
    // Every CancellationService write locks the row via findByIdForUpdate.
    when(orders.findByIdForUpdate(id)).thenReturn(Optional.of(order));
    return order;
  }

  @Test
  void cancellingAConfirmedOrderMovesItToRefundingAndSubmitsARefund() {
    Order order = givenOrder(OrderStatus.CONFIRMED, "pi_1");
    when(payments.createRefund(order.getId(), "pi_1", 1))
        .thenReturn(new StripePaymentGateway.RefundResult("re_1", "pending"));

    OrderStatus result = service.requestCancellation(order.getId(), "damaged", ADMIN);

    assertThat(result).isEqualTo(OrderStatus.REFUNDING);
    assertThat(order.getCancellationReason()).isEqualTo("damaged");
    assertThat(order.getCancelledBy()).isEqualTo("admin-1");
    assertThat(order.getRefundId()).isEqualTo("re_1");
    assertThat(order.getRefundAttempts()).isEqualTo(1);
    verify(outbox, never()).save(any()); // no event until the refund actually succeeds
  }

  @Test
  void cancellingANonConfirmedOrderIsRejected() {
    Order order = givenOrder(OrderStatus.PAYING, "pi_1");

    assertThatThrownBy(() -> service.requestCancellation(order.getId(), "why", ADMIN))
        .isInstanceOf(OrderNotCancellableException.class);
    verifyNoInteractions(payments);
  }

  @Test
  void cancellingAnAlreadyRefundingOrderIsANoOp() {
    Order order = givenOrder(OrderStatus.REFUNDING, "pi_1");

    assertThat(service.requestCancellation(order.getId(), "why", ADMIN))
        .isEqualTo(OrderStatus.REFUNDING);
    verifyNoInteractions(payments);
  }

  @Test
  void aRejectedRefundRevertsTheOrderToConfirmed() {
    Order order = givenOrder(OrderStatus.CONFIRMED, "pi_1");
    when(payments.createRefund(anyLong(), anyString(), anyInt()))
        .thenThrow(new RefundRejectedException("boom", null));

    assertThatThrownBy(() -> service.requestCancellation(order.getId(), "why", ADMIN))
        .isInstanceOf(RefundRejectedException.class);

    assertThat(order.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
    // Minor fix: a reverted order carries no trace of the abandoned attempt.
    assertThat(order.getCancellationReason()).isNull();
    assertThat(order.getCancelledBy()).isNull();
    assertThat(order.getRefundId()).isNull();
    // But the attempt counter must survive the revert — the next attempt needs a fresh key.
    assertThat(order.getRefundAttempts()).isEqualTo(1);
  }

  @Test
  void anUnknownRefundOutcomeStaysRefundingSoTheWebhookCanStillCancelIt() {
    Order order = givenOrder(OrderStatus.CONFIRMED, "pi_1");
    // A timeout or 5xx: Stripe may well have created the refund.
    when(payments.createRefund(anyLong(), anyString(), anyInt()))
        .thenThrow(new PaymentGatewayException("read timed out", null));

    OrderStatus result = service.requestCancellation(order.getId(), "damaged", ADMIN);

    assertThat(result).isEqualTo(OrderStatus.REFUNDING);
    assertThat(order.getStatus()).isEqualTo(OrderStatus.REFUNDING);
    assertThat(order.getCancellationReason()).isEqualTo("damaged");
    assertThat(order.getCancelledBy()).isEqualTo("admin-1");

    // It had: the refund webhook must cancel the order and return the stock, not be ignored.
    service.confirmRefund(order.getId(), "re_1");

    assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
    verify(outbox).save(any());
  }

  @Test
  void confirmingTheRefundCancelsTheOrderAndEmitsOrderCancelled() {
    Order order = givenOrder(OrderStatus.REFUNDING, "pi_1");
    order.setCancellationReason("damaged");

    service.confirmRefund(order.getId(), "re_1");

    assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
    assertThat(order.getCancelledAt()).isNotNull();
    ArgumentCaptor<OutboxEvent> captor = ArgumentCaptor.forClass(OutboxEvent.class);
    verify(outbox).save(captor.capture());
    assertThat(captor.getValue().getEventType()).isEqualTo("OrderCancelled");
    assertThat(captor.getValue().getPayload()).contains("\"reason\":\"damaged\"");
  }

  @Test
  void confirmingARefundTwiceEmitsOneEvent() {
    Order order = givenOrder(OrderStatus.REFUNDING, "pi_1");

    service.confirmRefund(order.getId(), "re_1");
    service.confirmRefund(order.getId(), "re_1");

    verify(outbox, times(1)).save(any());
  }

  @Test
  void aFailedRefundRevertsToConfirmedWithoutEmitting() {
    Order order = givenOrder(OrderStatus.REFUNDING, "pi_1");
    order.setCancellationReason("damaged");
    order.setCancelledBy("admin-1");
    order.setRefundId("re_1");

    service.failRefund(order.getId(), "re_1", "refund_failed");

    assertThat(order.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
    // Minor fix: a reverted order carries no trace of the abandoned attempt.
    assertThat(order.getCancellationReason()).isNull();
    assertThat(order.getCancelledBy()).isNull();
    assertThat(order.getRefundId()).isNull();
    verifyNoInteractions(outbox);
  }

  @Test
  void aRefundFailingAfterCancellation_isRecordedOnce_andTheOrderStaysCancelled() {
    Order order = givenOrder(OrderStatus.CANCELLED, "pi_1");
    order.setCancellationReason("damaged");
    order.setRefundId("re_1");

    // Stripe reports one failure as several events.
    service.failRefund(order.getId(), "re_1", "refund_failed:expired_or_canceled_card");
    service.failRefund(order.getId(), "re_1", "refund_failed");

    assertThat(order.getRefundFailure()).isEqualTo("refund_failed:expired_or_canceled_card");
    // The stock went back when it was cancelled and may be sold again: nothing is undone.
    assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
    assertThat(order.getCancellationReason()).isEqualTo("damaged");
    assertThat(order.getRefundId()).isEqualTo("re_1");
    verifyNoInteractions(outbox);
    ArgumentCaptor<AuditEntry> entry = ArgumentCaptor.forClass(AuditEntry.class);
    verify(auditLog, times(1)).save(entry.capture());
    assertThat(entry.getValue().getAction()).isEqualTo(AuditLog.REFUND_FAILED);
    assertThat(entry.getValue().getDetails())
        .containsEntry("reason", "refund_failed:expired_or_canceled_card")
        .containsEntry("after_cancellation", true);
  }

  @Test
  void anotherRefundFailingDoesNotTouchACancelledOrder() {
    Order order = givenOrder(OrderStatus.CANCELLED, "pi_1");
    order.setRefundId("re_1");

    service.failRefund(order.getId(), "re_other", "refund_failed");

    assertThat(order.getRefundFailure()).isNull();
    verifyNoInteractions(auditLog, outbox);
  }

  @Test
  void reconcileAppliesTheStripeRefundStatus() {
    Order succeeded = givenOrder(OrderStatus.REFUNDING, "pi_1");
    succeeded.setRefundId("re_1");
    when(payments.getRefundStatus("re_1")).thenReturn("succeeded");

    service.reconcile(succeeded.getId());

    assertThat(succeeded.getStatus()).isEqualTo(OrderStatus.CANCELLED);
  }

  @Test
  void reconcileLeavesAPendingRefundAlone() {
    Order pending = givenOrder(OrderStatus.REFUNDING, "pi_1");
    pending.setRefundId("re_1");
    when(payments.getRefundStatus("re_1")).thenReturn("pending");

    service.reconcile(pending.getId());

    assertThat(pending.getStatus()).isEqualTo(OrderStatus.REFUNDING);
  }

  // ── Audit log (ADR-024) ──

  @Test
  void aCompletedCancellationRecordsWhoAskedAndHowItEnded() {
    Order order = givenOrder(OrderStatus.CONFIRMED, "pi_1");
    when(payments.createRefund(order.getId(), "pi_1", 1))
        .thenReturn(new StripePaymentGateway.RefundResult("re_1", "pending"));

    service.requestCancellation(order.getId(), "damaged", ADMIN);
    service.requestCancellation(order.getId(), "clicked twice", ADMIN); // no-op, not recorded
    service.confirmRefund(order.getId(), "re_1");
    service.confirmRefund(order.getId(), "re_1"); // redelivered webhook, not recorded

    List<AuditEntry> recorded = recorded(2);
    AuditEntry requested = recorded.get(0);
    assertThat(requested.getAction()).isEqualTo("order.cancel_requested");
    assertThat(requested.getActorId()).isEqualTo("admin-1");
    assertThat(requested.getActorEmail()).isEqualTo("admin@example.com");
    assertThat(requested.getEntityId()).isEqualTo(order.getId());
    assertThat(requested.getEntityLabel()).isEqualTo("GMR-2026-00001");
    assertThat(requested.getDetails())
        .isEqualTo(
            Map.of("reason", "damaged", "amount_cents", 22_599L, "currency", "USD", "attempt", 1));
    AuditEntry cancelled = recorded.get(1);
    assertThat(cancelled.getAction()).isEqualTo("order.cancelled");
    assertThat(cancelled.getActorId()).isEqualTo("system");
    assertThat(cancelled.getDetails()).isEqualTo(Map.of("refund_id", "re_1"));
  }

  @Test
  void aRefusedRefundRecordsStripesReason() {
    Order order = givenOrder(OrderStatus.CONFIRMED, "pi_1");
    when(payments.createRefund(anyLong(), anyString(), anyInt()))
        .thenThrow(
            new RefundRejectedException(
                "refused",
                new InvalidRequestException(
                    "already refunded", null, "req_1", "charge_already_refunded", 400, null)));

    assertThatThrownBy(() -> service.requestCancellation(order.getId(), "damaged", ADMIN))
        .isInstanceOf(RefundRejectedException.class);

    AuditEntry failed = recorded(2).get(1);
    assertThat(failed.getAction()).isEqualTo("order.refund_failed");
    assertThat(failed.getActorId()).isEqualTo("system");
    assertThat(failed.getDetails())
        .isEqualTo(Map.of("reason", "refund_rejected:charge_already_refunded", "attempt", 1));
  }

  @Test
  void theWebhooksRefundIdIsKeptWhenItArrivesBeforeOurs() {
    Order order = givenOrder(OrderStatus.REFUNDING, "pi_1"); // no refund id stored yet

    service.confirmRefund(order.getId(), "re_9");

    assertThat(order.getRefundId()).isEqualTo("re_9");
    assertThat(recorded(1).get(0).getDetails()).isEqualTo(Map.of("refund_id", "re_9"));
  }

  private List<AuditEntry> recorded(int count) {
    ArgumentCaptor<AuditEntry> captor = ArgumentCaptor.forClass(AuditEntry.class);
    verify(auditLog, times(count)).save(captor.capture());
    return captor.getAllValues();
  }

  // ── Finding 1 (stranded REFUNDING order with no refundId) × Finding 3 (per-attempt key)
  //    interaction: the resubmit must reuse the current attempt, never increment it. ──

  @Test
  void reconcileResubmitsAMissingRefundReusingTheCurrentAttemptNumber() {
    Order order = givenOrder(OrderStatus.REFUNDING, "pi_1");
    order.setRefundAttempts(1); // requestCancellation already incremented this to 1
    when(payments.createRefund(order.getId(), "pi_1", 1))
        .thenReturn(new StripePaymentGateway.RefundResult("re_1", "pending"));

    service.reconcile(order.getId());

    verify(payments).createRefund(order.getId(), "pi_1", 1);
    assertThat(order.getRefundId()).isEqualTo("re_1");
    // Must NOT increment on a resubmit — only requestCancellation starts a new attempt.
    assertThat(order.getRefundAttempts()).isEqualTo(1);
  }

  @Test
  void reconcileResubmitsAMissingRefundAndAppliesItsResult() {
    Order order = givenOrder(OrderStatus.REFUNDING, "pi_1");
    order.setRefundAttempts(2);
    when(payments.createRefund(order.getId(), "pi_1", 2))
        .thenReturn(new StripePaymentGateway.RefundResult("re_2", "succeeded"));

    service.reconcile(order.getId());

    assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
    assertThat(order.getRefundId()).isEqualTo("re_2");
    verify(outbox).save(any());
  }

  @Test
  void reconcileUsesTheRefundStripeAlreadyHasInsteadOfResubmitting() {
    Order order = givenOrder(OrderStatus.REFUNDING, "pi_1");
    order.setRefundAttempts(1);
    when(payments.findRefund("pi_1", 1))
        .thenReturn(Optional.of(new StripePaymentGateway.RefundResult("re_1", "succeeded")));

    service.reconcile(order.getId());

    assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
    assertThat(order.getRefundId()).isEqualTo("re_1");
    verify(payments, never()).createRefund(anyLong(), anyString(), anyInt());
  }

  @Test
  void reconcileRevertsWhenStripeRefusesTheResubmittedRefund() {
    Order order = givenOrder(OrderStatus.REFUNDING, "pi_1");
    order.setRefundAttempts(1);
    when(payments.createRefund(order.getId(), "pi_1", 1))
        .thenThrow(new RefundRejectedException("no such payment_intent", null));

    service.reconcile(order.getId());

    assertThat(order.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
    verifyNoInteractions(outbox);
  }

  @Test
  void reconcileLeavesTheOrderRefundingWhileTheOutcomeIsStillUnknown() {
    Order lookupFails = givenOrder(OrderStatus.REFUNDING, "pi_1");
    lookupFails.setRefundAttempts(1);
    when(payments.findRefund("pi_1", 1)).thenThrow(new PaymentGatewayException("timeout", null));
    Order resubmitFails = givenOrder(OrderStatus.REFUNDING, "pi_2");
    resubmitFails.setRefundAttempts(1);
    when(payments.createRefund(resubmitFails.getId(), "pi_2", 1))
        .thenThrow(new PaymentGatewayException("stored 500", null));

    service.reconcile(lookupFails.getId());
    service.reconcile(resubmitFails.getId());

    assertThat(lookupFails.getStatus()).isEqualTo(OrderStatus.REFUNDING);
    assertThat(resubmitFails.getStatus()).isEqualTo(OrderStatus.REFUNDING);
    // Never re-submit without a successful lookup first.
    verify(payments, never()).createRefund(lookupFails.getId(), "pi_1", 1);
  }
}

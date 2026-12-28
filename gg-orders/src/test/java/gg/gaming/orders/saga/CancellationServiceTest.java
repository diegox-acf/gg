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
import gg.gaming.orders.common.OrderStatus;
import gg.gaming.orders.order.Order;
import gg.gaming.orders.order.OrderRepository;
import gg.gaming.orders.outbox.OutboxEvent;
import gg.gaming.orders.outbox.OutboxRepository;
import gg.gaming.orders.payment.PaymentGatewayException;
import gg.gaming.orders.payment.RefundRejectedException;
import gg.gaming.orders.payment.StripePaymentGateway;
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

  private static final AtomicLong NEXT_ID = new AtomicLong(1);

  private OrderRepository orders;
  private OutboxRepository outbox;
  private StripePaymentGateway payments;
  private CancellationService service;

  @BeforeEach
  void setUp() {
    orders = Mockito.mock(OrderRepository.class);
    outbox = Mockito.mock(OutboxRepository.class);
    payments = Mockito.mock(StripePaymentGateway.class);
    PlatformTransactionManager txManager = Mockito.mock(PlatformTransactionManager.class);
    when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

    service = new CancellationService(orders, outbox, payments, new ObjectMapper(), txManager);
  }

  private Order givenOrder(OrderStatus status, String paymentIntentId) {
    Order order = new Order("GMR-2026-00001", "user-1", "key-1", "USD");
    order.setAmounts(20_000, 1_600, 999);
    long id = NEXT_ID.getAndIncrement();
    ReflectionTestUtils.setField(order, "id", id);
    order.setStatus(status);
    order.setPaymentIntentId(paymentIntentId);
    when(orders.findById(id)).thenReturn(Optional.of(order));
    // CancellationService.confirmRefund locks the row via findByIdForUpdate (finding 2).
    when(orders.findByIdForUpdate(id)).thenReturn(Optional.of(order));
    return order;
  }

  @Test
  void cancellingAConfirmedOrderMovesItToRefundingAndSubmitsARefund() {
    Order order = givenOrder(OrderStatus.CONFIRMED, "pi_1");
    when(payments.createRefund(order.getId(), "pi_1", 1))
        .thenReturn(new StripePaymentGateway.RefundResult("re_1", "pending"));

    OrderStatus result = service.requestCancellation(order.getId(), "damaged", "admin-1");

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

    assertThatThrownBy(() -> service.requestCancellation(order.getId(), "why", "admin-1"))
        .isInstanceOf(OrderNotCancellableException.class);
    verifyNoInteractions(payments);
  }

  @Test
  void cancellingAnAlreadyRefundingOrderIsANoOp() {
    Order order = givenOrder(OrderStatus.REFUNDING, "pi_1");

    assertThat(service.requestCancellation(order.getId(), "why", "admin-1"))
        .isEqualTo(OrderStatus.REFUNDING);
    verifyNoInteractions(payments);
  }

  @Test
  void aRejectedRefundRevertsTheOrderToConfirmed() {
    Order order = givenOrder(OrderStatus.CONFIRMED, "pi_1");
    when(payments.createRefund(anyLong(), anyString(), anyInt()))
        .thenThrow(new RefundRejectedException("boom", null));

    assertThatThrownBy(() -> service.requestCancellation(order.getId(), "why", "admin-1"))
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

    OrderStatus result = service.requestCancellation(order.getId(), "damaged", "admin-1");

    assertThat(result).isEqualTo(OrderStatus.REFUNDING);
    assertThat(order.getStatus()).isEqualTo(OrderStatus.REFUNDING);
    assertThat(order.getCancellationReason()).isEqualTo("damaged");
    assertThat(order.getCancelledBy()).isEqualTo("admin-1");

    // It had: the refund webhook must cancel the order and return the stock, not be ignored.
    service.confirmRefund(order.getId());

    assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
    verify(outbox).save(any());
  }

  @Test
  void confirmingTheRefundCancelsTheOrderAndEmitsOrderCancelled() {
    Order order = givenOrder(OrderStatus.REFUNDING, "pi_1");
    order.setCancellationReason("damaged");

    service.confirmRefund(order.getId());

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

    service.confirmRefund(order.getId());
    service.confirmRefund(order.getId());

    verify(outbox, times(1)).save(any());
  }

  @Test
  void aFailedRefundRevertsToConfirmedWithoutEmitting() {
    Order order = givenOrder(OrderStatus.REFUNDING, "pi_1");
    order.setCancellationReason("damaged");
    order.setCancelledBy("admin-1");
    order.setRefundId("re_1");

    service.failRefund(order.getId(), "refund_failed");

    assertThat(order.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
    // Minor fix: a reverted order carries no trace of the abandoned attempt.
    assertThat(order.getCancellationReason()).isNull();
    assertThat(order.getCancelledBy()).isNull();
    assertThat(order.getRefundId()).isNull();
    verifyNoInteractions(outbox);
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

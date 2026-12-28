package gg.gaming.orders.saga;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import gg.gaming.orders.common.OrderStatus;
import gg.gaming.orders.order.OrderRepository;
import java.util.Collection;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class SagaRecoveryWorkerTest {

  private OrderRepository orders;
  private SagaOrchestrator saga;
  private CancellationService cancellation;
  private SagaRecoveryWorker worker;

  @BeforeEach
  void setUp() {
    orders = mock(OrderRepository.class);
    saga = mock(SagaOrchestrator.class);
    cancellation = mock(CancellationService.class);
    worker = new SagaRecoveryWorker(orders, saga, cancellation);
  }

  @Test
  void scansNonTerminalStatusesAndRecoversEach() {
    when(orders.findIdAndStatusByStatusIn(anyCollection()))
        .thenReturn(
            List.of(
                idAndStatus(1L, OrderStatus.PENDING),
                idAndStatus(2L, OrderStatus.RESERVING),
                idAndStatus(3L, OrderStatus.PAYING)));

    worker.recoverStuckOrders();

    // It asks for all non-terminal statuses, including REFUNDING.
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Collection<OrderStatus>> statuses = ArgumentCaptor.forClass(Collection.class);
    verify(orders).findIdAndStatusByStatusIn(statuses.capture());
    org.assertj.core.api.Assertions.assertThat(statuses.getValue())
        .containsExactlyInAnyOrder(
            OrderStatus.PENDING, OrderStatus.RESERVING, OrderStatus.PAYING, OrderStatus.REFUNDING);

    verify(saga).recover(1L);
    verify(saga).recover(2L);
    verify(saga).recover(3L);
    verifyNoInteractions(cancellation);
  }

  @Test
  void refundingOrdersAreReconciledNotResumed() {
    when(orders.findIdAndStatusByStatusIn(argThat(s -> s.contains(OrderStatus.REFUNDING))))
        .thenReturn(List.of(idAndStatus(5L, OrderStatus.REFUNDING)));

    worker.recoverStuckOrders();

    verify(cancellation).reconcile(5L);
    verify(saga, never()).recover(5L); // the checkout saga must not touch a refunding order
  }

  @Test
  void oneFailingOrderDoesNotBlockTheRest() {
    when(orders.findIdAndStatusByStatusIn(anyCollection()))
        .thenReturn(
            List.of(
                idAndStatus(1L, OrderStatus.PENDING),
                idAndStatus(2L, OrderStatus.RESERVING),
                idAndStatus(3L, OrderStatus.PAYING)));
    doThrow(new RuntimeException("boom")).when(saga).recover(2L);

    worker.recoverStuckOrders();

    verify(saga).recover(1L);
    verify(saga).recover(2L);
    verify(saga).recover(3L); // still reached despite #2 throwing
  }

  @Test
  void aFailingReconcileDoesNotBlockTheRest() {
    when(orders.findIdAndStatusByStatusIn(anyCollection()))
        .thenReturn(
            List.of(
                idAndStatus(1L, OrderStatus.PAYING),
                idAndStatus(2L, OrderStatus.REFUNDING),
                idAndStatus(3L, OrderStatus.PAYING)));
    doThrow(new RuntimeException("boom")).when(cancellation).reconcile(2L);

    worker.recoverStuckOrders();

    verify(saga).recover(1L);
    verify(cancellation).reconcile(2L);
    verify(saga).recover(3L); // still reached despite #2 throwing
  }

  @Test
  void noStuckOrders_doesNothing() {
    when(orders.findIdAndStatusByStatusIn(anyCollection())).thenReturn(List.of());

    worker.recoverStuckOrders();

    verifyNoInteractions(saga);
    verifyNoInteractions(cancellation);
  }

  private static OrderRepository.IdAndStatus idAndStatus(long id, OrderStatus status) {
    return new OrderRepository.IdAndStatus() {
      @Override
      public long getId() {
        return id;
      }

      @Override
      public OrderStatus getStatus() {
        return status;
      }
    };
  }

  @SuppressWarnings("unchecked")
  private static Collection<OrderStatus> anyCollection() {
    return any(Collection.class);
  }
}

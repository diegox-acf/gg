package gg.gaming.orders.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import gg.gaming.orders.TestcontainersConfiguration;
import gg.gaming.orders.audit.Actor;
import gg.gaming.orders.audit.AuditEntry;
import gg.gaming.orders.audit.AuditLog;
import gg.gaming.orders.audit.AuditLogRepository;
import gg.gaming.orders.common.OrderStatus;
import gg.gaming.orders.order.Order;
import gg.gaming.orders.order.OrderRepository;
import gg.gaming.orders.payment.StripePaymentGateway;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Pageable;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Overlapping cancellation steps against real Postgres, where row locks decide who wins. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "orders.recovery.enabled=false")
class CancellationConcurrencyTest {

  private static final Actor ADMIN = new Actor("admin-1", "admin@example.com");

  @Autowired private CancellationService cancellation;
  @Autowired private AuditLogRepository auditLog;
  @Autowired private OrderRepository orders;
  @Autowired private PlatformTransactionManager txManager;
  @MockitoBean private StripePaymentGateway payments;

  /** Stripe can deliver the refund webhook before we have stored the id its API call returned. */
  @Test
  void savingTheRefundIdDoesNotUndoACancellationCommittedMeanwhile() {
    long orderId = confirmedOrder();
    CountDownLatch webhookHoldsTheRow = new CountDownLatch(1);
    CompletableFuture<?>[] webhook = new CompletableFuture<?>[1];
    when(payments.createRefund(anyLong(), anyString(), anyInt()))
        .thenAnswer(
            call -> {
              webhook[0] =
                  CompletableFuture.runAsync(
                      () ->
                          new TransactionTemplate(txManager)
                              .executeWithoutResult(
                                  tx -> {
                                    Order order = orders.findByIdForUpdate(orderId).orElseThrow();
                                    order.setStatus(OrderStatus.CANCELLED);
                                    orders.flush();
                                    webhookHoldsTheRow.countDown();
                                    pause(500); // commit only after the other side has started
                                  }));
              assertThat(webhookHoldsTheRow.await(10, TimeUnit.SECONDS)).isTrue();
              return new StripePaymentGateway.RefundResult("re_1", "succeeded");
            });

    cancellation.requestCancellation(orderId, "damaged", ADMIN);
    webhook[0].join();

    Order order = orders.findById(orderId).orElseThrow();
    assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
    assertThat(order.getRefundId()).isEqualTo("re_1");
  }

  @Test
  void twoOverlappingCancelsStartOneRefundAndLeaveOneRecord() throws Exception {
    long orderId = confirmedOrder();
    when(payments.createRefund(anyLong(), anyString(), anyInt()))
        .thenReturn(new StripePaymentGateway.RefundResult("re_1", "pending"));
    CountDownLatch rowIsLocked = new CountDownLatch(1);
    CompletableFuture<Void> holder =
        CompletableFuture.runAsync(
            () ->
                new TransactionTemplate(txManager)
                    .executeWithoutResult(
                        tx -> {
                          orders.findByIdForUpdate(orderId).orElseThrow();
                          rowIsLocked.countDown();
                          pause(500); // both cancels start while the row is held
                        }));
    assertThat(rowIsLocked.await(10, TimeUnit.SECONDS)).isTrue();

    CompletableFuture<Void> first = cancelAsync(orderId, "first");
    CompletableFuture<Void> second = cancelAsync(orderId, "second");
    CompletableFuture.allOf(holder, first, second).join();

    verify(payments, times(1)).createRefund(anyLong(), anyString(), anyInt());
    assertThat(orders.findById(orderId).orElseThrow().getRefundAttempts()).isEqualTo(1);
    assertThat(
            auditLog.findByEntityTypeAndEntityIdAndIdLessThanOrderByIdDesc(
                "order", orderId, Long.MAX_VALUE, Pageable.ofSize(10)))
        .extracting(AuditEntry::getAction)
        .containsExactly(AuditLog.CANCEL_REQUESTED);
  }

  private CompletableFuture<Void> cancelAsync(long orderId, String reason) {
    return CompletableFuture.runAsync(
        () -> cancellation.requestCancellation(orderId, reason, ADMIN));
  }

  private long confirmedOrder() {
    String unique = UUID.randomUUID().toString();
    Order order = new Order("GMR-2026-" + unique.substring(0, 5), "user-x", unique, "USD");
    order.setShippingAddress("Jane", "1 Main St", null, "LA", "CA", "90001", "US");
    order.setAmounts(20_000, 1_600, 999);
    order.setStatus(OrderStatus.CONFIRMED);
    order.setPaymentIntentId("pi_" + unique);
    return orders.save(order).getId();
  }

  private static void pause(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }
}

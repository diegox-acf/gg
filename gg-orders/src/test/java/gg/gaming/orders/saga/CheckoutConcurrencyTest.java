package gg.gaming.orders.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import gg.gaming.orders.TestcontainersConfiguration;
import gg.gaming.orders.common.OrderStatus;
import gg.gaming.orders.order.Order;
import gg.gaming.orders.order.OrderRepository;
import gg.gaming.orders.outbox.OutboxEvent;
import gg.gaming.orders.outbox.OutboxRepository;
import gg.gaming.orders.payment.StripePaymentGateway;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * When a second card pays just after a decline, the decline's webhook and the success's webhook can
 * both find the payment succeeded and finish the order at the same moment.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "orders.recovery.enabled=false")
class CheckoutConcurrencyTest {

  @Autowired private SagaOrchestrator saga;
  @Autowired private OrderRepository orders;
  @Autowired private OutboxRepository outbox;
  @Autowired private PlatformTransactionManager txManager;
  @MockitoBean private StripePaymentGateway payments;

  @Test
  void aLateDeclineAndASuccessConfirmTheOrderOnce() throws Exception {
    long orderId = payingOrder();
    when(payments.cancelPayment(anyString())).thenReturn("succeeded");
    CountDownLatch rowIsLocked = new CountDownLatch(1);
    CompletableFuture<Void> holder =
        CompletableFuture.runAsync(
            () ->
                new TransactionTemplate(txManager)
                    .executeWithoutResult(
                        tx -> {
                          orders.findByIdForUpdate(orderId).orElseThrow();
                          rowIsLocked.countDown();
                          pause(500); // both webhooks start while the row is held
                        }));
    assertThat(rowIsLocked.await(10, TimeUnit.SECONDS)).isTrue();

    CompletableFuture<Void> decline =
        CompletableFuture.runAsync(() -> saga.failPayment(orderId, "pi_1", "payment_failed"));
    CompletableFuture<Void> success =
        CompletableFuture.runAsync(() -> saga.confirmPayment(orderId));
    CompletableFuture.allOf(holder, decline, success).join();

    assertThat(orders.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.CONFIRMED);
    assertThat(outbox.findAll())
        .filteredOn(event -> event.getAggregateId() == orderId)
        .extracting(OutboxEvent::getEventType)
        .containsExactly("OrderConfirmed");
  }

  private long payingOrder() {
    String unique = UUID.randomUUID().toString();
    Order order = new Order("GMR-2026-" + unique.substring(0, 5), "user-x", unique, "USD");
    order.setShippingAddress("Jane", "1 Main St", null, "LA", "CA", "90001", "US");
    order.setAmounts(20_000, 1_600, 999);
    order.setStatus(OrderStatus.PAYING);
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

package gg.gaming.orders.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import gg.gaming.orders.TestcontainersConfiguration;
import gg.gaming.orders.common.OrderStatus;
import java.time.Instant;
import java.util.EnumSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.annotation.Transactional;

/**
 * Repository-level coverage for the cancellation columns (ADR-023) and the PaymentIntent lookup
 * refund webhooks rely on. Each test rolls back so seeded rows never leak between methods.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@Transactional
class OrderRepositoryTest {

  @Autowired private OrderRepository orders;

  @Test
  void findsAnOrderByItsPaymentIntentId() {
    Order order = orders.save(newPendingOrder());
    order.setPaymentIntentId("pi_test_123");
    orders.flush();

    assertThat(orders.findByPaymentIntentId("pi_test_123"))
        .map(Order::getId)
        .contains(order.getId());
  }

  @Test
  void findByIdForUpdateLocksAndReturnsTheOrder() {
    Order order = orders.save(newPendingOrder());
    orders.flush();

    assertThat(orders.findByIdForUpdate(order.getId())).map(Order::getId).contains(order.getId());
  }

  @Test
  void findIdAndStatusReturnsOnlyOrdersInTheGivenStatuses() {
    Order pending = orders.save(newPendingOrder());
    Order refunding = orders.save(newPendingOrder());
    refunding.setStatus(OrderStatus.REFUNDING);
    Order confirmed = orders.save(newPendingOrder());
    confirmed.setStatus(OrderStatus.CONFIRMED);
    orders.flush();

    // The recovery worker routes on the projected status, so each id must carry its own.
    assertThat(
            orders.findIdAndStatusByStatusIn(
                EnumSet.of(OrderStatus.PENDING, OrderStatus.REFUNDING)))
        .extracting(OrderRepository.IdAndStatus::getId, OrderRepository.IdAndStatus::getStatus)
        .contains(
            tuple(pending.getId(), OrderStatus.PENDING),
            tuple(refunding.getId(), OrderStatus.REFUNDING))
        .doesNotContain(tuple(confirmed.getId(), OrderStatus.CONFIRMED));
  }

  @Test
  void persistsCancellationFields() {
    Order order = orders.save(newPendingOrder());
    order.setStatus(OrderStatus.CANCELLED);
    order.setRefundId("re_test_1");
    order.setCancelledAt(Instant.parse("2026-08-09T12:00:00Z"));
    order.setCancellationReason("customer changed their mind");
    order.setCancelledBy("admin-user-id");
    order.setRefundAttempts(1);
    orders.flush();

    Order reloaded = orders.findById(order.getId()).orElseThrow();
    assertThat(reloaded.getRefundId()).isEqualTo("re_test_1");
    assertThat(reloaded.getCancellationReason()).isEqualTo("customer changed their mind");
    assertThat(reloaded.getCancelledBy()).isEqualTo("admin-user-id");
    assertThat(reloaded.getCancelledAt()).isEqualTo(Instant.parse("2026-08-09T12:00:00Z"));
    assertThat(reloaded.getRefundAttempts()).isEqualTo(1);
  }

  @Test
  void refundAttemptsDefaultsToZero() {
    Order order = orders.save(newPendingOrder());
    orders.flush();

    assertThat(orders.findById(order.getId()).orElseThrow().getRefundAttempts()).isZero();
  }

  private Order newPendingOrder() {
    String unique = UUID.randomUUID().toString();
    Order order = new Order("GMR-2026-" + unique.substring(0, 5), "user-x", unique, "USD");
    order.setShippingAddress("Jane", "1 Main St", null, "LA", "CA", "90001", "US");
    order.setAmounts(10_000, 800, 999);
    return order;
  }
}

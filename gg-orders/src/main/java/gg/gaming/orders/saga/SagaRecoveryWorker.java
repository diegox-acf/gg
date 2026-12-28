package gg.gaming.orders.saga;

import static gg.gaming.orders.common.OrderStatus.PAYING;
import static gg.gaming.orders.common.OrderStatus.PENDING;
import static gg.gaming.orders.common.OrderStatus.REFUNDING;
import static gg.gaming.orders.common.OrderStatus.RESERVING;

import gg.gaming.orders.common.OrderStatus;
import gg.gaming.orders.order.OrderRepository;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Resumes orders left in a non-terminal state by a crash (Milestone D3). Runs on a fixed delay; the
 * first scan fires shortly after startup (Spring's scheduler runs a {@code fixedDelay} task
 * immediately), so a crash mid-saga heals without manual intervention. Each order is recovered
 * independently — one failure never blocks the rest.
 *
 * <p>Two lifecycles are in scope, routed by status: PENDING/RESERVING/PAYING orders are still
 * checking out, so {@link SagaOrchestrator#recover} resumes them (reserve/pay are idempotent, and a
 * PAYING order is reconciled against Stripe, covering a missed webhook). A REFUNDING order is
 * instead waiting on the compensating saga (ADR-023) — {@link CancellationService#reconcile} asks
 * Stripe what happened to the refund. The two must never cross: sending a REFUNDING order through
 * the checkout saga, or a checkout-state order through refund reconciliation, would be wrong.
 *
 * <p>Disable with {@code orders.recovery.enabled=false}.
 */
@Component
@ConditionalOnProperty(prefix = "orders.recovery", name = "enabled", matchIfMissing = true)
public class SagaRecoveryWorker {

  private static final Logger log = LoggerFactory.getLogger(SagaRecoveryWorker.class);

  private static final Set<OrderStatus> RECOVERABLE =
      EnumSet.of(PENDING, RESERVING, PAYING, REFUNDING);

  private final OrderRepository orders;
  private final SagaOrchestrator saga;
  private final CancellationService cancellation;

  public SagaRecoveryWorker(
      OrderRepository orders, SagaOrchestrator saga, CancellationService cancellation) {
    this.orders = orders;
    this.saga = saga;
    this.cancellation = cancellation;
  }

  @Scheduled(fixedDelayString = "${orders.recovery.scan-interval-ms}")
  public void recoverStuckOrders() {
    List<OrderRepository.IdAndStatus> rows = orders.findIdAndStatusByStatusIn(RECOVERABLE);
    if (rows.isEmpty()) {
      return;
    }
    log.info("recovery scan — {} non-terminal order(s) to reconcile", rows.size());
    for (OrderRepository.IdAndStatus row : rows) {
      try {
        if (row.getStatus() == REFUNDING) {
          cancellation.reconcile(row.getId());
        } else {
          saga.recover(row.getId());
        }
      } catch (Exception e) {
        log.warn("recovery of order {} failed; will retry next scan", row.getId(), e);
      }
    }
  }
}

package gg.gaming.orders.saga;

import static gg.gaming.orders.common.OrderStatus.CANCELLED;
import static gg.gaming.orders.common.OrderStatus.CONFIRMED;
import static gg.gaming.orders.common.OrderStatus.REFUNDING;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import gg.gaming.orders.common.OrderStatus;
import gg.gaming.orders.common.Tracing;
import gg.gaming.orders.order.Order;
import gg.gaming.orders.order.OrderNotFoundException;
import gg.gaming.orders.order.OrderRepository;
import gg.gaming.orders.outbox.OutboxEvent;
import gg.gaming.orders.outbox.OutboxRepository;
import gg.gaming.orders.payment.PaymentGatewayException;
import gg.gaming.orders.payment.StripePaymentGateway;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Drives the compensating saga (ADR-023): {@code CONFIRMED → REFUNDING → CANCELLED}. The refund is
 * submitted to Stripe and the terminal transition is made by the refund webhook (ADR-020's stance,
 * extended to refunds); a failed refund reverts to CONFIRMED so the admin can retry.
 *
 * <p>Stock returns exactly once, on entry to CANCELLED — the {@code OrderCancelled} outbox row is
 * written in the same transaction as the status change (ADR-006), so there is never a window where
 * the goods are back in the pool but the money is not.
 *
 * <p>Lives beside {@link SagaOrchestrator} rather than inside it: the checkout saga and this
 * compensating saga are separate lifecycles. Follows the same transaction discipline — each status
 * change is its own short transaction, and the Stripe call always happens between transactions,
 * never inside one.
 */
@Service
public class CancellationService {

  private static final Logger log = LoggerFactory.getLogger(CancellationService.class);
  private static final String ORDERS_TOPIC = "orders.order-created";

  /**
   * Outcome of the guard-and-transition step run inside its own transaction. Exactly one of the two
   * fields is populated: {@code settledStatus} when the order was already REFUNDING/CANCELLED (the
   * caller should return it as-is, without touching Stripe), or {@code paymentIntentId} when the
   * order was just moved CONFIRMED → REFUNDING (the caller should proceed to submit a refund).
   */
  private record BeginOutcome(OrderStatus settledStatus, String paymentIntentId) {}

  private final OrderRepository orders;
  private final OutboxRepository outbox;
  private final StripePaymentGateway payments;
  private final ObjectMapper objectMapper;
  private final TransactionTemplate tx;

  public CancellationService(
      OrderRepository orders,
      OutboxRepository outbox,
      StripePaymentGateway payments,
      ObjectMapper objectMapper,
      PlatformTransactionManager txManager) {
    this.orders = orders;
    this.outbox = outbox;
    this.payments = payments;
    this.objectMapper = objectMapper;
    this.tx = new TransactionTemplate(txManager);
  }

  /**
   * Moves a CONFIRMED order to REFUNDING and submits a full refund to Stripe. Idempotent: an order
   * already REFUNDING or CANCELLED is returned unchanged, without contacting Stripe again. Throws
   * {@link OrderNotCancellableException} from any other state.
   */
  public OrderStatus requestCancellation(long orderId, String reason, String actor) {
    BeginOutcome begin = tx.execute(status -> beginRefund(orderId, reason, actor));
    if (begin.settledStatus() != null) {
      return begin.settledStatus(); // idempotent re-entry
    }

    try {
      StripePaymentGateway.RefundResult refund =
          payments.createRefund(orderId, begin.paymentIntentId());
      tx.executeWithoutResult(status -> managed(orderId).setRefundId(refund.id()));
      log.info(
          "order {} REFUNDING — refund {} submitted ({})", orderId, refund.id(), refund.status());
      return REFUNDING;
    } catch (PaymentGatewayException e) {
      // No refund was created, so no webhook will arrive. Put the order back.
      log.warn("order {} refund submission failed — reverting to CONFIRMED", orderId, e);
      tx.executeWithoutResult(status -> managed(orderId).setStatus(CONFIRMED));
      throw e;
    }
  }

  /** Guard + CONFIRMED → REFUNDING transition, in its own transaction. */
  private BeginOutcome beginRefund(long orderId, String reason, String actor) {
    Order order = managed(orderId);
    if (order.getStatus() == REFUNDING || order.getStatus() == CANCELLED) {
      return new BeginOutcome(order.getStatus(), null);
    }
    if (order.getStatus() != CONFIRMED) {
      throw new OrderNotCancellableException(orderId, order.getStatus());
    }
    order.setStatus(REFUNDING);
    order.setCancellationReason(reason);
    order.setCancelledBy(actor);
    return new BeginOutcome(null, order.getPaymentIntentId());
  }

  /** Webhook entry point for a succeeded refund. Idempotent: a no-op if already CANCELLED. */
  public void confirmRefund(long orderId) {
    tx.executeWithoutResult(
        status -> {
          Order order = managed(orderId);
          if (order.getStatus() == CANCELLED) {
            return;
          }
          if (order.getStatus() != REFUNDING) {
            log.warn("order {} is {} — ignoring refund confirmation", orderId, order.getStatus());
            return;
          }
          order.setStatus(CANCELLED);
          order.setCancelledAt(Instant.now());
          outbox.save(
              new OutboxEvent(
                  "Order",
                  orderId,
                  "OrderCancelled",
                  ORDERS_TOPIC,
                  cancelledPayload(order),
                  Tracing.currentTraceId(),
                  Tracing.currentTraceParent()));
          log.info("order {} CANCELLED — refund complete", orderId);
        });
  }

  /** Webhook entry point for a failed refund: revert so the admin can retry. */
  public void failRefund(long orderId, String reason) {
    tx.executeWithoutResult(
        status -> {
          Order order = managed(orderId);
          if (order.getStatus() != REFUNDING) {
            return;
          }
          order.setStatus(CONFIRMED);
          log.warn("order {} refund failed ({}) — back to CONFIRMED", orderId, reason);
        });
  }

  /** Recovery: ask Stripe what actually happened to a stuck REFUNDING order. */
  public void reconcile(long orderId) {
    Order order = managed(orderId);
    if (order.getStatus() != REFUNDING || order.getRefundId() == null) {
      return;
    }
    String status;
    try {
      status = payments.getRefundStatus(order.getRefundId());
    } catch (PaymentGatewayException e) {
      log.warn("recover order {} — could not query Stripe; will retry next scan", orderId, e);
      return;
    }
    switch (status) {
      case "succeeded" -> confirmRefund(orderId);
      case "failed", "canceled" -> failRefund(orderId, "refund_" + status);
      // "pending" — Stripe is still working. Leave it; the webhook or a later scan resolves it.
      default -> log.info("recover order {} — refund {}; leaving REFUNDING", orderId, status);
    }
  }

  private String cancelledPayload(Order order) {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("order_id", order.getId());
    payload.put("order_number", order.getOrderNumber());
    payload.put("user_id", order.getUserId());
    payload.put("status", CANCELLED.name());
    payload.put("total_cents", order.getTotalCents());
    payload.put("currency", order.getCurrency());
    payload.put("reason", order.getCancellationReason());
    payload.put("occurred_at", Instant.now().toString());
    try {
      return objectMapper.writeValueAsString(payload);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("failed to serialize OrderCancelled payload", e);
    }
  }

  private Order managed(long orderId) {
    return orders.findById(orderId).orElseThrow(() -> new OrderNotFoundException(orderId));
  }
}

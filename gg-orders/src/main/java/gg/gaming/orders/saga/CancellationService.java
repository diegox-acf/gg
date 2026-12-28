package gg.gaming.orders.saga;

import static gg.gaming.orders.common.OrderStatus.CANCELLED;
import static gg.gaming.orders.common.OrderStatus.CONFIRMED;
import static gg.gaming.orders.common.OrderStatus.REFUNDING;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import gg.gaming.orders.audit.Actor;
import gg.gaming.orders.audit.AuditLog;
import gg.gaming.orders.common.OrderStatus;
import gg.gaming.orders.common.Tracing;
import gg.gaming.orders.order.Order;
import gg.gaming.orders.order.OrderNotFoundException;
import gg.gaming.orders.order.OrderRepository;
import gg.gaming.orders.outbox.OutboxEvent;
import gg.gaming.orders.outbox.OutboxRepository;
import gg.gaming.orders.payment.PaymentGatewayException;
import gg.gaming.orders.payment.RefundRejectedException;
import gg.gaming.orders.payment.StripePaymentGateway;
import java.time.Instant;
import java.util.Collections;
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
 * extended to refunds); a failed or refused refund reverts to CONFIRMED so the admin can retry. If
 * the outcome of the submission is unknown (a timeout, a 5xx), the order stays REFUNDING, because
 * the money may already be on its way back.
 *
 * <p>The request and its outcome are written to the {@link AuditLog} in the same transaction as the
 * status change they describe (ADR-024).
 *
 * <p>Stock returns exactly once, on entry to CANCELLED — the {@code OrderCancelled} outbox row is
 * written in the same transaction as the status change (ADR-006), so there is never a window where
 * the goods are back in the pool but the money is not. That "exactly once" also has to survive two
 * kinds of concurrency, not just sequential re-entry:
 *
 * <ul>
 *   <li><b>Overlapping callers</b> — admin requests, refund webhooks and a recovery-worker {@link
 *       #reconcile} can race. Every write locks the row ({@link OrderRepository#findByIdForUpdate})
 *       so the second caller blocks until the first commits, then sees its result and no-ops
 *       instead of emitting a second event or saving a stale row over it.
 *   <li><b>A refund whose id was never persisted</b> — a crash right after {@code createRefund}, or
 *       a submission with an unknown outcome. {@link #reconcile} looks the refund up at Stripe and
 *       only re-submits if there is none, under the same per-attempt idempotency key so it can't
 *       create a second one (see {@link #settleMissingRefund}).
 * </ul>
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
   * Outcome of the guard-and-transition step run inside its own transaction. Exactly one of {@code
   * settledStatus} / {@code paymentIntentId} is populated: {@code settledStatus} when the order was
   * already REFUNDING/CANCELLED (the caller returns it as-is, without touching Stripe), or {@code
   * paymentIntentId} (with {@code attempt}) when the order was just moved CONFIRMED → REFUNDING
   * (the caller proceeds to submit a refund for that attempt).
   */
  private record BeginOutcome(OrderStatus settledStatus, String paymentIntentId, int attempt) {}

  private final OrderRepository orders;
  private final OutboxRepository outbox;
  private final StripePaymentGateway payments;
  private final AuditLog audit;
  private final ObjectMapper objectMapper;
  private final TransactionTemplate tx;

  public CancellationService(
      OrderRepository orders,
      OutboxRepository outbox,
      StripePaymentGateway payments,
      AuditLog audit,
      ObjectMapper objectMapper,
      PlatformTransactionManager txManager) {
    this.orders = orders;
    this.outbox = outbox;
    this.payments = payments;
    this.audit = audit;
    this.objectMapper = objectMapper;
    this.tx = new TransactionTemplate(txManager);
  }

  /**
   * Moves a CONFIRMED order to REFUNDING and submits a full refund to Stripe. Idempotent: an order
   * already REFUNDING or CANCELLED is returned unchanged, without contacting Stripe again. Throws
   * {@link OrderNotCancellableException} from any other state.
   *
   * <p>{@code Order.refundAttempts} is incremented here, and only here — this is the one place a
   * new attempt is deliberately started. {@link #settleMissingRefund} reuses the same number so it
   * never mints a second live refund for one attempt.
   */
  public OrderStatus requestCancellation(long orderId, String reason, Actor actor) {
    BeginOutcome begin = tx.execute(status -> beginRefund(orderId, reason, actor));
    if (begin.settledStatus() != null) {
      return begin.settledStatus(); // idempotent re-entry
    }

    try {
      StripePaymentGateway.RefundResult refund =
          payments.createRefund(orderId, begin.paymentIntentId(), begin.attempt());
      saveRefundId(orderId, refund.id());
      log.info(
          "order {} REFUNDING — refund {} submitted ({})", orderId, refund.id(), refund.status());
      return REFUNDING;
    } catch (RefundRejectedException e) {
      // No refund was created, so no webhook will arrive. Put the order back.
      log.warn("order {} — Stripe refused the refund", orderId, e);
      failRefund(orderId, null, e.reason());
      throw e;
    } catch (PaymentGatewayException e) {
      // Stripe may have created the refund. Reverting would make us ignore its webhook: money
      // returned, order still CONFIRMED, stock never returned. The recovery worker settles it.
      log.warn("order {} refund outcome unknown — staying REFUNDING", orderId, e);
      return REFUNDING;
    }
  }

  /**
   * Guard + CONFIRMED → REFUNDING transition (incrementing the attempt counter), in one
   * transaction.
   */
  private BeginOutcome beginRefund(long orderId, String reason, Actor actor) {
    Order order = lockedForUpdate(orderId);
    if (order.getStatus() == REFUNDING || order.getStatus() == CANCELLED) {
      return new BeginOutcome(order.getStatus(), null, 0);
    }
    if (order.getStatus() != CONFIRMED) {
      throw new OrderNotCancellableException(orderId, order.getStatus());
    }
    order.setStatus(REFUNDING);
    order.setCancellationReason(reason);
    order.setCancelledBy(actor.id());
    order.setTraceParent(Tracing.currentTraceParent()); // the refund continues this request's trace
    int attempt = order.getRefundAttempts() + 1;
    order.setRefundAttempts(attempt);
    audit.record(
        actor,
        AuditLog.CANCEL_REQUESTED,
        order,
        Map.of(
            "reason",
            reason,
            "amount_cents",
            order.getTotalCents(),
            "currency",
            order.getCurrency(),
            "attempt",
            attempt));
    return new BeginOutcome(null, order.getPaymentIntentId(), attempt);
  }

  /**
   * Stores the refund Stripe created. Its webhook may already have finished the attempt: a
   * cancelled order still gets the id, but one that went back to CONFIRMED carries no trace of it.
   */
  private void saveRefundId(long orderId, String refundId) {
    tx.executeWithoutResult(
        status -> {
          Order order = lockedForUpdate(orderId);
          if (order.getStatus() != CONFIRMED) {
            order.setRefundId(refundId);
          }
        });
  }

  /**
   * Webhook entry point for a succeeded refund. Idempotent: a no-op if already CANCELLED.
   *
   * <p>Locks the row ({@link OrderRepository#findByIdForUpdate}) so an overlapping caller — the
   * webhook and a recovery-worker {@link #reconcile} can genuinely race — serializes instead of
   * both passing the REFUNDING guard and each writing an {@code OrderCancelled} row.
   */
  public void confirmRefund(long orderId, String refundId) {
    tx.executeWithoutResult(
        status -> {
          Order order = lockedForUpdate(orderId);
          if (order.getStatus() == CANCELLED) {
            return;
          }
          if (order.getStatus() != REFUNDING) {
            log.warn("order {} is {} — ignoring refund confirmation", orderId, order.getStatus());
            return;
          }
          Tracing.resume(
              order.getTraceParent(), "OrderCancelled", orderId, () -> cancel(order, refundId));
        });
  }

  private void cancel(Order order, String refundId) {
    order.setStatus(CANCELLED);
    order.setCancelledAt(Instant.now());
    if (order.getRefundId() == null) {
      order.setRefundId(refundId);
    }
    audit.record(
        Actor.SYSTEM,
        AuditLog.CANCELLED,
        order,
        Collections.singletonMap("refund_id", order.getRefundId()));
    outbox.save(
        new OutboxEvent(
            "Order",
            order.getId(),
            "OrderCancelled",
            ORDERS_TOPIC,
            cancelledPayload(order),
            Tracing.currentTraceId(),
            Tracing.currentTraceParent()));
    log.info("order {} CANCELLED — refund complete", order.getId());
  }

  /**
   * The refund failed or was refused: revert so the admin can retry. The order keeps no trace of
   * the attempt, so the audit log is where the reason stays visible.
   *
   * <p>A refund can also fail <em>after</em> Stripe reported it as done, once the order is already
   * CANCELLED — see {@link #recordLateFailure}.
   *
   * @param refundId the refund that failed; null if Stripe refused to create one
   */
  public void failRefund(long orderId, String refundId, String reason) {
    tx.executeWithoutResult(
        status -> {
          Order order = lockedForUpdate(orderId);
          if (order.getStatus() == CANCELLED) {
            recordLateFailure(order, refundId, reason);
            return;
          }
          if (order.getStatus() != REFUNDING) {
            return;
          }
          revertToConfirmed(order);
          Tracing.resume(
              order.getTraceParent(),
              "refund failed",
              orderId,
              () ->
                  audit.record(
                      Actor.SYSTEM,
                      AuditLog.REFUND_FAILED,
                      order,
                      Map.of("reason", reason, "attempt", order.getRefundAttempts())));
          log.warn("order {} refund failed ({}) — back to CONFIRMED", orderId, reason);
        });
  }

  /**
   * The customer was never paid back, although the order was cancelled on the strength of that
   * refund (ADR-028). The order stays CANCELLED: its stock is back on sale, and Stripe asks for the
   * customer to be repaid another way rather than for a new refund. Stripe sends several events for
   * one failure, so only the first is kept.
   */
  private void recordLateFailure(Order order, String refundId, String reason) {
    if (refundId == null
        || !refundId.equals(order.getRefundId())
        || order.getRefundFailure() != null) {
      return;
    }
    order.setRefundFailure(reason);
    Tracing.resume(
        order.getTraceParent(),
        "refund failed",
        order.getId(),
        () ->
            audit.record(
                Actor.SYSTEM,
                AuditLog.REFUND_FAILED,
                order,
                Map.of(
                    "reason",
                    reason,
                    "attempt",
                    order.getRefundAttempts(),
                    "after_cancellation",
                    true)));
    log.error(
        "order {} is CANCELLED but its refund {} failed ({}) — repay the customer another way",
        order.getId(),
        refundId,
        reason);
  }

  /**
   * Reverts an abandoned cancellation attempt: back to CONFIRMED with no trace of the attempt left
   * on the order (otherwise a live order would carry a stale "cancelled by admin-1"). {@code
   * refundAttempts} is deliberately NOT reset — it must keep climbing so the next attempt gets a
   * fresh Stripe idempotency key rather than replaying this one's outcome.
   */
  private static void revertToConfirmed(Order order) {
    order.setStatus(CONFIRMED);
    order.setCancellationReason(null);
    order.setCancelledBy(null);
    order.setRefundId(null);
  }

  /** Recovery: ask Stripe what actually happened to a stuck REFUNDING order. */
  public void reconcile(long orderId) {
    Order order = managed(orderId);
    if (order.getStatus() != REFUNDING) {
      return;
    }
    StripePaymentGateway.RefundResult refund;
    try {
      refund =
          order.getRefundId() == null
              ? settleMissingRefund(orderId, order)
              : new StripePaymentGateway.RefundResult(
                  order.getRefundId(), payments.getRefundStatus(order.getRefundId()));
    } catch (RefundRejectedException e) {
      // The lookup found no refund and Stripe won't create one, so retrying can't help.
      log.warn("recover order {} — Stripe refused the refund", orderId, e);
      failRefund(orderId, null, e.reason());
      return;
    } catch (PaymentGatewayException e) {
      log.warn("recover order {} — could not query Stripe; will retry next scan", orderId, e);
      return;
    }
    applyRefundStatus(orderId, refund);
  }

  /**
   * A REFUNDING order with no {@code refundId} means we never learned what Stripe did: the process
   * died before persisting the id, or the submission timed out or hit a 5xx. Looks the refund up
   * first, and re-submits only if this attempt created none. The re-submit reuses the CURRENT
   * {@code refundAttempts} (never incrementing it here), which keeps the same Stripe idempotency
   * key: if the original request is still in flight, this returns its refund instead of creating a
   * second one and refunding the customer twice.
   */
  private StripePaymentGateway.RefundResult settleMissingRefund(long orderId, Order order) {
    int attempt = order.getRefundAttempts();
    String paymentIntentId = order.getPaymentIntentId();
    log.warn("order {} REFUNDING with no refund id — settling (attempt {})", orderId, attempt);
    StripePaymentGateway.RefundResult refund =
        payments
            .findRefund(paymentIntentId, attempt)
            .orElseGet(() -> payments.createRefund(orderId, paymentIntentId, attempt));
    saveRefundId(orderId, refund.id());
    return refund;
  }

  private void applyRefundStatus(long orderId, StripePaymentGateway.RefundResult refund) {
    switch (refund.status()) {
      case "succeeded" -> confirmRefund(orderId, refund.id());
      case "failed", "canceled" -> failRefund(orderId, refund.id(), "refund_" + refund.status());
      // "pending" — Stripe is still working. Leave it; the webhook or a later scan resolves it.
      default ->
          log.info("recover order {} — refund {}; leaving REFUNDING", orderId, refund.status());
    }
  }

  // Deliberately NOT sharing an abstraction with SagaOrchestrator.terminalPayload — the two
  // payloads are similar by coincidence, not by contract with each other; each has its own
  // contract with the Inventory consumer instead. Keep them independently editable, but keep
  // them pointing at each other so a shape change to one prompts a look at the other.
  private String cancelledPayload(Order order) {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("order_id", order.getId());
    payload.put("order_number", order.getOrderNumber());
    payload.put("user_id", order.getUserId());
    payload.put("status", order.getStatus().name());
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

  private Order lockedForUpdate(long orderId) {
    return orders.findByIdForUpdate(orderId).orElseThrow(() -> new OrderNotFoundException(orderId));
  }
}

package gg.gaming.orders.saga;

import static gg.gaming.orders.common.OrderStatus.CANCELLED;
import static gg.gaming.orders.common.OrderStatus.CONFIRMED;
import static gg.gaming.orders.common.OrderStatus.FAILED;
import static gg.gaming.orders.common.OrderStatus.PAYING;
import static gg.gaming.orders.common.OrderStatus.PENDING;
import static gg.gaming.orders.common.OrderStatus.REFUNDING;
import static gg.gaming.orders.common.OrderStatus.RESERVING;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import gg.gaming.orders.common.OrderStatus;
import gg.gaming.orders.common.Tracing;
import gg.gaming.orders.inventory.InsufficientStockException;
import gg.gaming.orders.inventory.InventoryClient;
import gg.gaming.orders.inventory.InventoryUnavailableException;
import gg.gaming.orders.order.Order;
import gg.gaming.orders.order.OrderRepository;
import gg.gaming.orders.outbox.OutboxEvent;
import gg.gaming.orders.outbox.OutboxRepository;
import gg.gaming.orders.payment.PaymentGatewayException;
import gg.gaming.orders.payment.StripePaymentGateway;
import java.time.Instant;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Drives the checkout saga (ADR-018, UC-05): {@code PENDING → RESERVING → PAYING → CONFIRMED |
 * FAILED}. Orders is the orchestrator; stock is reserved over synchronous REST, and the terminal
 * outcome is emitted as an {@code OrderConfirmed}/{@code OrderFailed} outbox event that Inventory
 * consumes to commit or release the reservation (compensation).
 *
 * <p>Each status transition is its own short transaction; the REST reserve happens between
 * transactions (never inside one). {@link #begin} is <strong>resumable and idempotent</strong>: it
 * skips already-completed steps based on the persisted status, re-running a terminal order is a
 * no-op, and the reserve call is idempotent in Inventory — so the Milestone-D3 recovery worker can
 * call it to resume a crashed saga.
 *
 * <p>Payment is <strong>asynchronous</strong> (ADR-020) and <strong>confirmed by the
 * browser</strong> (ADR-021): at PAYING the saga creates an <em>unconfirmed</em> PaymentIntent and
 * returns its {@code client_secret}; the storefront confirms the card with Stripe Elements. The
 * order rests in PAYING until Stripe delivers a webhook, which calls {@link #confirmPayment}/{@link
 * #failPayment} to make the terminal transition. {@link #begin} therefore returns with the order in
 * PAYING on the happy path, not CONFIRMED.
 */
@Service
public class SagaOrchestrator {

  private static final Logger log = LoggerFactory.getLogger(SagaOrchestrator.class);
  private static final String ORDERS_TOPIC = "orders.order-created";

  /** Allowed forward transitions of the saga state machine. */
  private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED =
      new EnumMap<>(OrderStatus.class);

  static {
    ALLOWED.put(PENDING, EnumSet.of(RESERVING, FAILED));
    ALLOWED.put(RESERVING, EnumSet.of(PAYING, FAILED));
    ALLOWED.put(PAYING, EnumSet.of(CONFIRMED, FAILED));
    ALLOWED.put(CONFIRMED, EnumSet.of(REFUNDING));
    ALLOWED.put(REFUNDING, EnumSet.of(CANCELLED, CONFIRMED));
    ALLOWED.put(CANCELLED, EnumSet.noneOf(OrderStatus.class));
    ALLOWED.put(FAILED, EnumSet.noneOf(OrderStatus.class));
  }

  private final OrderRepository orders;
  private final OutboxRepository outbox;
  private final InventoryClient inventory;
  private final StripePaymentGateway payments;
  private final ObjectMapper objectMapper;
  private final TransactionTemplate tx;

  public SagaOrchestrator(
      OrderRepository orders,
      OutboxRepository outbox,
      InventoryClient inventory,
      StripePaymentGateway payments,
      ObjectMapper objectMapper,
      PlatformTransactionManager txManager) {
    this.orders = orders;
    this.outbox = outbox;
    this.inventory = inventory;
    this.payments = payments;
    this.objectMapper = objectMapper;
    this.tx = new TransactionTemplate(txManager);
  }

  /**
   * Advances the order toward PAYING, resuming from whatever status it is in, and returns the
   * outcome. On success the order rests in PAYING and the result carries the PaymentIntent {@code
   * client_secret} for the browser to confirm (Stripe Elements, ADR-021); a reserve/gateway failure
   * returns a FAILED result with no secret.
   */
  public CheckoutResult begin(long orderId) {
    Order order =
        orders
            .findWithItemsById(orderId)
            .orElseThrow(() -> new IllegalStateException("order not found: " + orderId));

    if (checkoutSettled(order.getStatus())) {
      return new CheckoutResult(orderId, order.getStatus(), null); // idempotent re-entry
    }

    // Step 1 — reserve stock (PENDING/RESERVING). Reserve is idempotent, so re-entry is safe.
    if (order.getStatus() == PENDING || order.getStatus() == RESERVING) {
      transition(orderId, RESERVING);
      try {
        inventory.reserve(orderId, reserveItems(order));
      } catch (InsufficientStockException e) {
        log.info("order {} FAILED — insufficient stock", orderId);
        finishFailed(orderId, "insufficient_stock");
        return new CheckoutResult(orderId, FAILED, null);
      } catch (InventoryUnavailableException e) {
        log.warn("order {} FAILED — inventory unavailable", orderId, e);
        finishFailed(orderId, "inventory_unavailable");
        return new CheckoutResult(orderId, FAILED, null);
      }
      transition(orderId, PAYING);
    }

    // Step 2 — create the PaymentIntent (PAYING) and return its client_secret. The terminal
    // transition is the webhook's job later; re-entry after an intent exists returns that one's
    // secret, so a customer whose first response got lost can still pay the same order.
    Order paying = managed(orderId);
    if (paying.getStatus() == PAYING) {
      return paying.getPaymentIntentId() == null
          ? initiatePayment(paying)
          : new CheckoutResult(
              orderId, PAYING, payments.getClientSecret(paying.getPaymentIntentId()));
    }
    return new CheckoutResult(orderId, currentStatus(orderId), null);
  }

  /**
   * PAYING step: create an unconfirmed PaymentIntent, persist its id, and return its client_secret;
   * a gateway error (no intent created → no webhook) fails the order.
   */
  private CheckoutResult initiatePayment(Order order) {
    long orderId = order.getId();
    try {
      StripePaymentGateway.PaymentIntentResult intent =
          payments.createPaymentIntent(
              orderId, order.getTotalCents(), order.getCurrency(), order.getOrderNumber());
      tx.executeWithoutResult(status -> managed(orderId).setPaymentIntentId(intent.id()));
      log.info("order {} PAYING — awaiting card confirmation (intent {})", orderId, intent.id());
      return new CheckoutResult(orderId, PAYING, intent.clientSecret());
    } catch (PaymentGatewayException e) {
      log.warn("order {} FAILED — payment gateway error", orderId, e);
      finishFailed(orderId, "payment_error");
      return new CheckoutResult(orderId, FAILED, null);
    }
  }

  /**
   * Webhook entry point for a successful payment ({@code payment_intent.succeeded}). Idempotent: a
   * no-op if the order is already terminal.
   */
  public void confirmPayment(long orderId) {
    finishConfirmed(orderId);
  }

  /**
   * Webhook entry point for a declined payment ({@code payment_intent.payment_failed}). Idempotent:
   * a no-op if the checkout is already settled. Inventory releases the reservation off OrderFailed.
   *
   * <p>After a decline Stripe still accepts another card on the same PaymentIntent, so it is closed
   * <em>before</em> the order fails (ADR-027): a FAILED order can never be charged. If another card
   * got there first, the order is paid and is confirmed instead. A {@link PaymentGatewayException}
   * leaves the order in PAYING and reaches Stripe as a 500, so it delivers the webhook again.
   */
  public void failPayment(long orderId, String paymentIntentId, String reason) {
    if (checkoutSettled(currentStatus(orderId))) {
      return;
    }
    String status = payments.cancelPayment(paymentIntentId);
    switch (status) {
      case "canceled" -> {
        log.info("order {} FAILED — {}", orderId, reason);
        finishFailed(orderId, reason);
      }
      case "succeeded" -> {
        log.info("order {} was paid with another card after a decline ({})", orderId, reason);
        confirmPayment(orderId);
      }
      // Another card is going through. Its own webhook, or the recovery worker, settles the order.
      default -> log.info("order {} declined, but its payment is now '{}'", orderId, status);
    }
  }

  /**
   * Resumes a non-terminal order toward a terminal state (Milestone D3 recovery). Safe to call on
   * any order: terminal orders are a no-op. A PAYING order with a PaymentIntent is reconciled
   * against Stripe (its webhook may have been missed); anything else re-enters {@link #begin} (the
   * reserve and pay-initiation steps are idempotent; the returned client_secret is unused here
   * since no browser is waiting).
   */
  public void recover(long orderId) {
    Order order =
        orders
            .findWithItemsById(orderId)
            .orElseThrow(() -> new IllegalStateException("order not found: " + orderId));

    if (checkoutSettled(order.getStatus())) {
      return;
    }
    if (order.getStatus() == PAYING && order.getPaymentIntentId() != null) {
      reconcilePayment(orderId, order.getPaymentIntentId());
    } else {
      // PENDING/RESERVING, or PAYING before the intent was persisted
      Tracing.resume(order.getTraceParent(), "resume checkout", orderId, () -> begin(orderId));
    }
  }

  /** Queries Stripe for the PaymentIntent's real outcome and applies the matching transition. */
  private void reconcilePayment(long orderId, String paymentIntentId) {
    String status;
    try {
      status = payments.getPaymentStatus(paymentIntentId);
    } catch (PaymentGatewayException e) {
      log.warn("recover order {} — could not query Stripe; will retry next scan", orderId, e);
      return;
    }
    switch (status) {
      case "succeeded" -> confirmPayment(orderId);
      // Explicitly cancelled — nothing more will arrive, so fail it.
      case "canceled" -> finishFailed(orderId, "payment_canceled");
      // Anything else (requires_payment_method, requires_action, processing) is the customer still
      // confirming the card in the browser (ADR-021): leave it in PAYING. A *decline* is reported
      // by
      // the payment_intent.payment_failed webhook, not here, and also leaves the intent in
      // requires_payment_method (which is retryable) — so reconciliation must never fail on that
      // state. A genuinely abandoned checkout is cleaned up later by the reservation TTL sweeper.
      default ->
          log.info(
              "recover order {} — PaymentIntent '{}'; awaiting customer confirmation, leaving PAYING",
              orderId,
              status);
    }
  }

  /** Moves the order to {@code next} in its own transaction; a no-op if already there. */
  private void transition(long orderId, OrderStatus next) {
    tx.executeWithoutResult(
        status -> {
          Order order = managed(orderId);
          if (order.getStatus() == next) {
            return;
          }
          guard(orderId, order.getStatus(), next);
          order.setStatus(next);
        });
  }

  /** CONFIRMED + an {@code OrderConfirmed} outbox event, atomically. Idempotent on re-delivery. */
  private void finishConfirmed(long orderId) {
    tx.executeWithoutResult(
        status -> {
          Order order = lockedForUpdate(orderId);
          if (order.getStatus() == FAILED) {
            // Not reachable through a decline, which closes the payment first (ADR-027).
            log.error(
                "order {} is FAILED but its payment succeeded — refund it in Stripe", orderId);
            return;
          }
          if (checkoutSettled(order.getStatus())) {
            return;
          }
          guard(orderId, order.getStatus(), CONFIRMED);
          finish(order, CONFIRMED, "OrderConfirmed", null);
          log.info("order {} CONFIRMED", orderId);
        });
  }

  /** FAILED + an {@code OrderFailed} outbox event, atomically (Inventory releases on consume). */
  private void finishFailed(long orderId, String reason) {
    tx.executeWithoutResult(
        status -> {
          Order order = lockedForUpdate(orderId);
          if (checkoutSettled(order.getStatus())) {
            return;
          }
          finish(order, FAILED, "OrderFailed", reason);
        });
  }

  /**
   * The terminal status and its outbox event, in the checkout's trace even when a webhook or the
   * recovery worker is what finishes the order. Inventory's commit or release follows the event.
   */
  private void finish(Order order, OrderStatus terminal, String eventType, String reason) {
    Tracing.resume(
        order.getTraceParent(),
        eventType,
        order.getId(),
        () -> {
          order.setStatus(terminal);
          outbox.save(
              new OutboxEvent(
                  "Order",
                  order.getId(),
                  eventType,
                  ORDERS_TOPIC,
                  terminalPayload(order, eventType, reason),
                  Tracing.currentTraceId(),
                  Tracing.currentTraceParent()));
        });
  }

  // CancellationService.cancelledPayload is a near-verbatim copy of this method for the
  // OrderCancelled event. Not shared on purpose — each has its own contract with the Inventory
  // consumer — but keep them pointing at each other so a shape change to one prompts a look at
  // the other.
  private String terminalPayload(Order order, String eventType, String reason) {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("order_id", order.getId());
    payload.put("order_number", order.getOrderNumber());
    payload.put("user_id", order.getUserId());
    payload.put("status", order.getStatus().name());
    payload.put("total_cents", order.getTotalCents());
    payload.put("currency", order.getCurrency());
    if (reason != null) {
      payload.put("reason", reason);
    }
    payload.put("occurred_at", Instant.now().toString());
    try {
      return objectMapper.writeValueAsString(payload);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("failed to serialize " + eventType + " payload", e);
    }
  }

  private Order managed(long orderId) {
    return orders
        .findById(orderId)
        .orElseThrow(() -> new IllegalStateException("order not found: " + orderId));
  }

  /** For the terminal transitions: two webhooks can try to finish the same order at once. */
  private Order lockedForUpdate(long orderId) {
    return orders
        .findByIdForUpdate(orderId)
        .orElseThrow(() -> new IllegalStateException("order not found: " + orderId));
  }

  private OrderStatus currentStatus(long orderId) {
    return managed(orderId).getStatus();
  }

  private static java.util.List<InventoryClient.ReserveItem> reserveItems(Order order) {
    return order.getLineItems().stream()
        .map(li -> new InventoryClient.ReserveItem(li.getProductId(), li.getQuantity()))
        .toList();
  }

  private static void guard(long orderId, OrderStatus from, OrderStatus to) {
    if (!ALLOWED.getOrDefault(from, Set.of()).contains(to)) {
      throw new IllegalOrderTransitionException(orderId, from, to);
    }
  }

  /** Nothing further will happen to this order. */
  static boolean isTerminal(OrderStatus status) {
    return status == FAILED || status == CANCELLED;
  }

  /**
   * The checkout saga is over: {@link #begin}, {@link #confirmPayment} and {@link #failPayment}
   * treat these as no-ops. Wider than {@link #isTerminal} because a REFUNDING or CANCELLED order
   * has completed checkout — a late payment_intent.succeeded must not drag it back to CONFIRMED.
   */
  static boolean checkoutSettled(OrderStatus status) {
    return status == CONFIRMED || status == FAILED || status == REFUNDING || status == CANCELLED;
  }
}

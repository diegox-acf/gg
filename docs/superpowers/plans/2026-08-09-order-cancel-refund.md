# Order Cancellation with Stripe Refunds — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let an admin cancel a `CONFIRMED` order, refunding the customer via Stripe and returning the committed stock to the pool, exactly once.

**Architecture:** A compensating saga over the completed checkout saga. Orders adds `REFUNDING` and `CANCELLED` states; the refund is submitted to Stripe and the terminal transition is made by a webhook (extending ADR-020). On entry to `CANCELLED`, an `OrderCancelled` outbox row is written in the same transaction; Inventory consumes it and transitions reservations `COMMITTED → RETURNED`, returning stock.

**Tech Stack:** Java 21 / Spring Boot 3.5.x + Flyway + JPA (Orders), Go + pgx + franz-go (Inventory), Next.js 15 + TypeScript (admin console), Stripe Java SDK, Kafka.

**Spec:** `docs/superpowers/specs/2026-08-09-order-cancel-refund-design.md`

## Global Constraints

- **Money is `long` cents.** Never `double`/`float`. (`gg-orders/CLAUDE.md`)
- **Never edit an applied migration.** Add `V{n+1}__…` (Orders/Flyway) or `00000{n+1}_…` (Inventory/golang-migrate). Inventory migrations must be `IF NOT EXISTS`-idempotent.
- **Migration version numbers are unique.** Inventory currently ends at `000006`; the next is `000007`. Two files sharing a version make golang-migrate refuse to open the directory.
- **Every state change that must produce an event writes its outbox row in the same transaction** (ADR-006).
- **Idempotency on all mutating ops.** Stripe calls carry an idempotency key; consumers dedup by `event_id`.
- **Orders code style:** Spotless + Google Java Format. Run `./gradlew spotlessApply` before committing.
- **Admin endpoints** live under `/admin/**` and are guarded by the existing role interceptors (403 without `admin` in `X-User-Roles`, ADR-022).
- **Test commands:** `make orders-test`, `make inventory-test`, `cd gg-storefront && pnpm check-types`.
- **Java Testcontainers on Windows** needs `DOCKER_HOST=npipe:////./pipe/dockerDesktopLinuxEngine` (already wired in `gg-orders/build.gradle.kts`).
- **Never use `window.confirm`** in admin UI — it blocks the browser automation used for verification. Use an inline confirm panel.

---

### Task 1: Order status vocabulary and the terminal-predicate split

**Files:**
- Modify: `gg-orders/src/main/java/gg/gaming/orders/common/OrderStatus.java`
- Modify: `gg-orders/src/main/java/gg/gaming/orders/saga/SagaOrchestrator.java:60-69` (ALLOWED map), `:105-107`, `:236-264`, `:319-321`
- Test: `gg-orders/src/test/java/gg/gaming/orders/saga/SagaOrchestratorTest.java`

**Interfaces:**
- Consumes: nothing.
- Produces: `OrderStatus.REFUNDING`, `OrderStatus.CANCELLED`; `SagaOrchestrator.checkoutSettled(OrderStatus)` and `SagaOrchestrator.isTerminal(OrderStatus)` as package-visible statics.

This task changes the state machine only. No refund behaviour yet — the point is to prove the existing checkout saga still behaves once `CONFIRMED` gains an outgoing edge.

- [ ] **Step 1: Write the failing tests**

Add to `SagaOrchestratorTest`:

```java
@Test
void confirmedIsNoLongerTerminalButIsStillSettled() {
  assertThat(SagaOrchestrator.isTerminal(OrderStatus.CONFIRMED)).isFalse();
  assertThat(SagaOrchestrator.checkoutSettled(OrderStatus.CONFIRMED)).isTrue();
}

@Test
void cancelledAndFailedAreTerminal() {
  assertThat(SagaOrchestrator.isTerminal(OrderStatus.CANCELLED)).isTrue();
  assertThat(SagaOrchestrator.isTerminal(OrderStatus.FAILED)).isTrue();
}

@Test
void refundingIsSettledForCheckoutButNotTerminal() {
  assertThat(SagaOrchestrator.checkoutSettled(OrderStatus.REFUNDING)).isTrue();
  assertThat(SagaOrchestrator.isTerminal(OrderStatus.REFUNDING)).isFalse();
}
```

- [ ] **Step 2: Run to verify they fail**

Run: `cd gg-orders && ./gradlew test --tests '*SagaOrchestratorTest*'`
Expected: FAIL — `REFUNDING` / `CANCELLED` do not exist, `checkoutSettled` undefined.

- [ ] **Step 3: Add the enum constants**

In `OrderStatus.java`, append after `FAILED`:

```java
  REFUNDING,
  CANCELLED
```

- [ ] **Step 4: Split the predicate in `SagaOrchestrator`**

Replace the private `isTerminal` with two package-visible statics:

```java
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
```

Replace every existing `isTerminal(...)` call inside `begin`, `recover`, `finishConfirmed` and `finishFailed` with `checkoutSettled(...)`.

- [ ] **Step 5: Extend the ALLOWED transition map**

In the static initialiser, replace the `CONFIRMED` entry and add the two new ones:

```java
    ALLOWED.put(CONFIRMED, EnumSet.of(REFUNDING));
    ALLOWED.put(REFUNDING, EnumSet.of(CANCELLED, CONFIRMED));
    ALLOWED.put(CANCELLED, EnumSet.noneOf(OrderStatus.class));
```

- [ ] **Step 6: Run the whole Orders suite**

Run: `make orders-test`
Expected: PASS. If an existing test asserted `CONFIRMED` was terminal, update it to assert `checkoutSettled` instead — that is the intended semantic change.

- [ ] **Step 7: Commit**

```bash
cd gg-orders && ./gradlew spotlessApply
git add src/main/java/gg/gaming/orders/common/OrderStatus.java \
        src/main/java/gg/gaming/orders/saga/SagaOrchestrator.java \
        src/test/java/gg/gaming/orders/saga/SagaOrchestratorTest.java
git commit -m "feat(orders): add REFUNDING/CANCELLED and split the terminal predicate"
```

---

### Task 2: Orders schema for cancellation

**Files:**
- Create: `gg-orders/src/main/resources/db/migration/V5__order_cancellation.sql`
- Modify: `gg-orders/src/main/java/gg/gaming/orders/order/Order.java`
- Modify: `gg-orders/src/main/java/gg/gaming/orders/order/OrderRepository.java`
- Test: `gg-orders/src/test/java/gg/gaming/orders/order/OrderRepositoryTest.java`

**Interfaces:**
- Consumes: `OrderStatus.REFUNDING` / `CANCELLED` (Task 1).
- Produces: `Order.getRefundId()` / `setRefundId(String)`, `getCancelledAt()` / `setCancelledAt(Instant)`, `getCancellationReason()` / `setCancellationReason(String)`, `getCancelledBy()` / `setCancelledBy(String)`; `OrderRepository.findByPaymentIntentId(String) : Optional<Order>`.

The `CHECK` constraint and the recovery worker's partial index both hardcode the old status list — miss either and cancellation fails at runtime, not compile time.

- [ ] **Step 1: Write the failing test**

```java
@Test
void findsAnOrderByItsPaymentIntentId() {
  Order order = orders.save(newPendingOrder());
  order.setPaymentIntentId("pi_test_123");
  orders.flush();

  assertThat(orders.findByPaymentIntentId("pi_test_123")).map(Order::getId)
      .contains(order.getId());
}

@Test
void persistsCancellationFields() {
  Order order = orders.save(newPendingOrder());
  order.setStatus(OrderStatus.CANCELLED);
  order.setRefundId("re_test_1");
  order.setCancelledAt(Instant.parse("2026-08-09T12:00:00Z"));
  order.setCancellationReason("customer changed their mind");
  order.setCancelledBy("admin-user-id");
  orders.flush();

  Order reloaded = orders.findById(order.getId()).orElseThrow();
  assertThat(reloaded.getRefundId()).isEqualTo("re_test_1");
  assertThat(reloaded.getCancellationReason()).isEqualTo("customer changed their mind");
  assertThat(reloaded.getCancelledBy()).isEqualTo("admin-user-id");
  assertThat(reloaded.getCancelledAt()).isEqualTo(Instant.parse("2026-08-09T12:00:00Z"));
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `cd gg-orders && ./gradlew test --tests '*OrderRepositoryTest*'`
Expected: FAIL — methods undefined; `CANCELLED` violates the CHECK constraint.

- [ ] **Step 3: Write the migration**

`V5__order_cancellation.sql`:

```sql
-- Admin cancellation of a CONFIRMED order: refund + stock return (ADR-023).

ALTER TABLE orders DROP CONSTRAINT orders_status_check;
ALTER TABLE orders ADD CONSTRAINT orders_status_check
    CHECK (status IN ('PENDING','RESERVING','PAYING','CONFIRMED','FAILED','REFUNDING','CANCELLED'));

ALTER TABLE orders ADD COLUMN refund_id           VARCHAR(100);
ALTER TABLE orders ADD COLUMN cancelled_at        TIMESTAMPTZ;
ALTER TABLE orders ADD COLUMN cancellation_reason VARCHAR(500);
ALTER TABLE orders ADD COLUMN cancelled_by        VARCHAR(255);

-- The recovery worker's work set. REFUNDING must stay in it (its webhook can be missed),
-- CANCELLED must drop out of it.
DROP INDEX idx_orders_status_created;
CREATE INDEX idx_orders_status_created ON orders (created_at)
    WHERE status NOT IN ('CONFIRMED', 'FAILED', 'CANCELLED');

-- Refund webhooks identify the order by PaymentIntent, not by metadata.
CREATE INDEX idx_orders_payment_intent ON orders (payment_intent_id);
```

Confirm the constraint's real name first — `\d orders` in psql. If it differs, use the actual name.

- [ ] **Step 4: Add the entity fields**

In `Order.java`, alongside the existing columns:

```java
  @Column(name = "refund_id")
  private String refundId;

  @Column(name = "cancelled_at")
  private Instant cancelledAt;

  @Column(name = "cancellation_reason")
  private String cancellationReason;

  @Column(name = "cancelled_by")
  private String cancelledBy;
```

With a getter and setter for each, following the style of `getPaymentIntentId()` / `setPaymentIntentId(…)`.

- [ ] **Step 5: Add the repository lookup**

In `OrderRepository`:

```java
  /** Refund webhooks carry the PaymentIntent id, not our order id. */
  Optional<Order> findByPaymentIntentId(String paymentIntentId);
```

- [ ] **Step 6: Run the tests**

Run: `make orders-test`
Expected: PASS.

- [ ] **Step 7: Commit**

```bash
cd gg-orders && ./gradlew spotlessApply
git add src/main/resources/db/migration/V5__order_cancellation.sql \
        src/main/java/gg/gaming/orders/order/Order.java \
        src/main/java/gg/gaming/orders/order/OrderRepository.java \
        src/test/java/gg/gaming/orders/order/OrderRepositoryTest.java
git commit -m "feat(orders): schema + entity fields for order cancellation"
```

---

### Task 3: Stripe refund adapter

**Files:**
- Modify: `gg-orders/src/main/java/gg/gaming/orders/payment/StripePaymentGateway.java`
- Test: `gg-orders/src/test/java/gg/gaming/orders/payment/StripePaymentGatewayTest.java`

**Interfaces:**
- Consumes: `PaymentGatewayException` (existing).
- Produces: `StripePaymentGateway.RefundResult(String id, String status)`; `createRefund(long orderId, String paymentIntentId) : RefundResult`; `getRefundStatus(String refundId) : String`.

Mirrors the existing `createPaymentIntent` / `getPaymentStatus` pair, including the idempotency-key discipline.

- [ ] **Step 1: Write the failing test**

The Stripe SDK's statics can't be mocked without a wrapper, so assert the contract that is testable — the idempotency key format, which is what makes a retried refund safe:

```java
@Test
void refundIdempotencyKeyIsDerivedFromTheOrderId() {
  assertThat(StripePaymentGateway.refundIdempotencyKey(42L)).isEqualTo("order-42-refund");
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `cd gg-orders && ./gradlew test --tests '*StripePaymentGatewayTest*'`
Expected: FAIL — `refundIdempotencyKey` undefined.

- [ ] **Step 3: Implement**

Add to `StripePaymentGateway`:

```java
  /** The bits of a created Refund the saga needs: its id (persisted) and current status. */
  public record RefundResult(String id, String status) {}

  static String refundIdempotencyKey(long orderId) {
    return "order-" + orderId + "-refund";
  }

  /**
   * Refunds a PaymentIntent in full. Idempotent via {@link #refundIdempotencyKey}: a retried
   * request returns the same Refund rather than issuing a second one. Throws {@link
   * PaymentGatewayException} when no refund could be created — no refund means no webhook, so the
   * caller reverts the order to CONFIRMED.
   */
  public RefundResult createRefund(long orderId, String paymentIntentId) {
    RefundCreateParams params =
        RefundCreateParams.builder()
            .setPaymentIntent(paymentIntentId)
            .putMetadata("order_id", Long.toString(orderId))
            .build();
    RequestOptions options =
        RequestOptions.builder().setIdempotencyKey(refundIdempotencyKey(orderId)).build();
    try {
      Refund refund = Refund.create(params, options);
      log.info("order {} refund {} created, status={}", orderId, refund.getId(), refund.getStatus());
      return new RefundResult(refund.getId(), refund.getStatus());
    } catch (StripeException e) {
      throw new PaymentGatewayException("stripe createRefund failed: " + e.getMessage(), e);
    }
  }

  /**
   * Current status of a Refund ({@code succeeded}, {@code pending}, {@code failed}, {@code
   * canceled}). Used by the recovery worker to reconcile an order stuck in REFUNDING.
   */
  public String getRefundStatus(String refundId) {
    try {
      return Refund.retrieve(refundId).getStatus();
    } catch (StripeException e) {
      throw new PaymentGatewayException("stripe retrieveRefund failed: " + e.getMessage(), e);
    }
  }
```

Imports: `com.stripe.model.Refund`, `com.stripe.param.RefundCreateParams`.

- [ ] **Step 4: Run the tests**

Run: `cd gg-orders && ./gradlew test --tests '*StripePaymentGatewayTest*'`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
cd gg-orders && ./gradlew spotlessApply
git add src/main/java/gg/gaming/orders/payment/StripePaymentGateway.java \
        src/test/java/gg/gaming/orders/payment/StripePaymentGatewayTest.java
git commit -m "feat(orders): Stripe refund create/retrieve adapter"
```

---

### Task 4: Cancellation saga

**Files:**
- Create: `gg-orders/src/main/java/gg/gaming/orders/saga/CancellationService.java`
- Create: `gg-orders/src/main/java/gg/gaming/orders/saga/OrderNotCancellableException.java`
- Test: `gg-orders/src/test/java/gg/gaming/orders/saga/CancellationServiceTest.java`

**Interfaces:**
- Consumes: `OrderStatus.REFUNDING`/`CANCELLED`, `SagaOrchestrator.checkoutSettled` (Task 1); `Order` cancellation setters (Task 2); `StripePaymentGateway.createRefund`/`getRefundStatus`/`RefundResult` (Task 3); existing `OrderRepository`, `OutboxRepository`, `OutboxEvent`, `Tracing`.
- Produces: `CancellationService.requestCancellation(long orderId, String reason, String actor) : OrderStatus`; `confirmRefund(long orderId)`; `failRefund(long orderId, String reason)`; `reconcile(long orderId)`; `OrderNotCancellableException(long orderId, OrderStatus status)`.

Lives beside `SagaOrchestrator` rather than inside it: the checkout saga and the compensating saga are separate lifecycles, and `SagaOrchestrator` is already 320 lines.

- [ ] **Step 1: Write the failing tests**

```java
@Test
void cancellingAConfirmedOrderMovesItToRefundingAndSubmitsARefund() {
  Order order = givenOrder(OrderStatus.CONFIRMED, "pi_1");
  when(payments.createRefund(order.getId(), "pi_1"))
      .thenReturn(new StripePaymentGateway.RefundResult("re_1", "pending"));

  OrderStatus result = service.requestCancellation(order.getId(), "damaged", "admin-1");

  assertThat(result).isEqualTo(OrderStatus.REFUNDING);
  assertThat(order.getCancellationReason()).isEqualTo("damaged");
  assertThat(order.getCancelledBy()).isEqualTo("admin-1");
  assertThat(order.getRefundId()).isEqualTo("re_1");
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
void aGatewayFailureRevertsTheOrderToConfirmed() {
  Order order = givenOrder(OrderStatus.CONFIRMED, "pi_1");
  when(payments.createRefund(anyLong(), anyString()))
      .thenThrow(new PaymentGatewayException("boom", null));

  assertThatThrownBy(() -> service.requestCancellation(order.getId(), "why", "admin-1"))
      .isInstanceOf(PaymentGatewayException.class);
  assertThat(order.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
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

  service.failRefund(order.getId(), "refund_failed");

  assertThat(order.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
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
```

- [ ] **Step 2: Run to verify they fail**

Run: `cd gg-orders && ./gradlew test --tests '*CancellationServiceTest*'`
Expected: FAIL — `CancellationService` does not exist.

- [ ] **Step 3: Write the exception**

```java
package gg.gaming.orders.saga;

import gg.gaming.orders.common.OrderStatus;

/** Thrown when a cancellation is requested for an order that is not CONFIRMED. */
public class OrderNotCancellableException extends RuntimeException {
  public OrderNotCancellableException(long orderId, OrderStatus status) {
    super("order " + orderId + " cannot be cancelled from " + status);
  }
}
```

- [ ] **Step 4: Write `CancellationService`**

Structure — follow `SagaOrchestrator`'s transaction discipline exactly: each status change is its own short transaction, and the Stripe call happens *between* transactions, never inside one.

```java
package gg.gaming.orders.saga;

import static gg.gaming.orders.common.OrderStatus.CANCELLED;
import static gg.gaming.orders.common.OrderStatus.CONFIRMED;
import static gg.gaming.orders.common.OrderStatus.REFUNDING;

/**
 * Drives the compensating saga (ADR-023): {@code CONFIRMED → REFUNDING → CANCELLED}. The refund is
 * submitted to Stripe and the terminal transition is made by the webhook (ADR-020's stance,
 * extended to refunds); a failed refund reverts to CONFIRMED so the admin can retry.
 *
 * <p>Stock returns exactly once, on entry to CANCELLED — the {@code OrderCancelled} outbox row is
 * written in the same transaction as the status change (ADR-006), so there is never a window where
 * the goods are back in the pool but the money is not.
 */
@Service
public class CancellationService {

  private static final Logger log = LoggerFactory.getLogger(CancellationService.class);
  private static final String ORDERS_TOPIC = "orders.order-created";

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
   * already REFUNDING or CANCELLED is returned unchanged. Throws {@link
   * OrderNotCancellableException} from any other state.
   */
  public OrderStatus requestCancellation(long orderId, String reason, String actor) {
    OrderStatus current = tx.execute(s -> {
      Order order = managed(orderId);
      if (order.getStatus() == REFUNDING || order.getStatus() == CANCELLED) {
        return order.getStatus(); // idempotent re-entry
      }
      if (order.getStatus() != CONFIRMED) {
        throw new OrderNotCancellableException(orderId, order.getStatus());
      }
      order.setStatus(REFUNDING);
      order.setCancellationReason(reason);
      order.setCancelledBy(actor);
      return null; // signals "proceed to refund"
    });
    if (current != null) {
      return current;
    }

    String paymentIntentId = tx.execute(s -> managed(orderId).getPaymentIntentId());
    try {
      StripePaymentGateway.RefundResult refund = payments.createRefund(orderId, paymentIntentId);
      tx.executeWithoutResult(s -> managed(orderId).setRefundId(refund.id()));
      log.info("order {} REFUNDING — refund {} submitted ({})", orderId, refund.id(), refund.status());
      return REFUNDING;
    } catch (PaymentGatewayException e) {
      // No refund was created, so no webhook will arrive. Put the order back.
      log.warn("order {} refund submission failed — reverting to CONFIRMED", orderId, e);
      tx.executeWithoutResult(s -> managed(orderId).setStatus(CONFIRMED));
      throw e;
    }
  }

  /** Webhook entry point for a succeeded refund. Idempotent: a no-op if already CANCELLED. */
  public void confirmRefund(long orderId) {
    tx.executeWithoutResult(s -> {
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
      outbox.save(new OutboxEvent(
          "Order", orderId, "OrderCancelled", ORDERS_TOPIC,
          cancelledPayload(order), Tracing.currentTraceId(), Tracing.currentTraceParent()));
      log.info("order {} CANCELLED — refund complete", orderId);
    });
  }

  /** Webhook entry point for a failed refund: revert so the admin can retry. */
  public void failRefund(long orderId, String reason) {
    tx.executeWithoutResult(s -> {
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
    return orders.findById(orderId)
        .orElseThrow(() -> new OrderNotFoundException(orderId));
  }
}
```

- [ ] **Step 5: Run the tests**

Run: `cd gg-orders && ./gradlew test --tests '*CancellationServiceTest*'`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
cd gg-orders && ./gradlew spotlessApply
git add src/main/java/gg/gaming/orders/saga/CancellationService.java \
        src/main/java/gg/gaming/orders/saga/OrderNotCancellableException.java \
        src/test/java/gg/gaming/orders/saga/CancellationServiceTest.java
git commit -m "feat(orders): cancellation saga with Stripe refund + OrderCancelled event"
```

---

### Task 5: Admin cancel endpoint

**Files:**
- Create: `gg-orders/src/main/java/gg/gaming/orders/admin/CancelOrderRequest.java`
- Modify: `gg-orders/src/main/java/gg/gaming/orders/admin/AdminOrderController.java`
- Modify: `gg-orders/src/main/java/gg/gaming/orders/admin/AdminApiExceptionHandler.java`
- Test: `gg-orders/src/test/java/gg/gaming/orders/admin/AdminOrderControllerTest.java`

**Interfaces:**
- Consumes: `CancellationService.requestCancellation` (Task 4); `AdminOrderService.getOrder` (existing).
- Produces: `POST /admin/orders/{id}/cancel`.

- [ ] **Step 1: Write the failing tests**

```java
@Test
void cancellingAConfirmedOrderReturns200() throws Exception {
  when(cancellation.requestCancellation(7L, "damaged", "admin-1"))
      .thenReturn(OrderStatus.REFUNDING);

  mockMvc.perform(post("/admin/orders/7/cancel")
          .header("X-User-Roles", "admin")
          .header("X-User-Id", "admin-1")
          .contentType(MediaType.APPLICATION_JSON)
          .content("{\"reason\":\"damaged\"}"))
      .andExpect(status().isOk());
}

@Test
void cancellingWithoutTheAdminRoleReturns403() throws Exception {
  mockMvc.perform(post("/admin/orders/7/cancel")
          .header("X-User-Id", "someone")
          .contentType(MediaType.APPLICATION_JSON)
          .content("{\"reason\":\"damaged\"}"))
      .andExpect(status().isForbidden());
}

@Test
void aBlankReasonReturns400() throws Exception {
  mockMvc.perform(post("/admin/orders/7/cancel")
          .header("X-User-Roles", "admin")
          .header("X-User-Id", "admin-1")
          .contentType(MediaType.APPLICATION_JSON)
          .content("{\"reason\":\"  \"}"))
      .andExpect(status().isBadRequest());
}

@Test
void cancellingANonConfirmedOrderReturns409() throws Exception {
  when(cancellation.requestCancellation(anyLong(), anyString(), anyString()))
      .thenThrow(new OrderNotCancellableException(7L, OrderStatus.PAYING));

  mockMvc.perform(post("/admin/orders/7/cancel")
          .header("X-User-Roles", "admin")
          .header("X-User-Id", "admin-1")
          .contentType(MediaType.APPLICATION_JSON)
          .content("{\"reason\":\"damaged\"}"))
      .andExpect(status().isConflict());
}
```

- [ ] **Step 2: Run to verify they fail**

Run: `cd gg-orders && ./gradlew test --tests '*AdminOrderControllerTest*'`
Expected: FAIL — 404, no such mapping.

- [ ] **Step 3: Write the request DTO**

```java
package gg.gaming.orders.admin;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Body of {@code POST /admin/orders/{id}/cancel}. */
public record CancelOrderRequest(@NotBlank @Size(max = 500) String reason) {}
```

- [ ] **Step 4: Add the endpoint**

In `AdminOrderController`, inject `CancellationService` alongside `AdminOrderService` and add:

```java
  /**
   * Cancels a CONFIRMED order: refunds the customer in full and returns the stock (ADR-023).
   * Idempotent — an order already REFUNDING or CANCELLED is returned unchanged.
   */
  @PostMapping("/{id}/cancel")
  OrderSummaryResponse cancel(
      @PathVariable long id,
      @Valid @RequestBody CancelOrderRequest request,
      @RequestHeader(value = "X-User-Id", required = false) String actor) {
    cancellation.requestCancellation(id, request.reason().trim(), actor);
    return admin.getOrderSummary(id);
  }
```

- [ ] **Step 5: Map the exceptions**

In `AdminApiExceptionHandler`:

```java
  @ExceptionHandler(OrderNotCancellableException.class)
  ResponseEntity<Map<String, String>> onNotCancellable(OrderNotCancellableException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler(PaymentGatewayException.class)
  ResponseEntity<Map<String, String>> onGatewayError(PaymentGatewayException e) {
    return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
        .body(Map.of("error", "refund could not be submitted"));
  }
```

Verify `MethodArgumentNotValidException` already maps to 400 there; if not, add it.

- [ ] **Step 6: Run the tests**

Run: `make orders-test`
Expected: PASS.

- [ ] **Step 7: Commit**

```bash
cd gg-orders && ./gradlew spotlessApply
git add src/main/java/gg/gaming/orders/admin/ src/test/java/gg/gaming/orders/admin/
git commit -m "feat(orders): POST /admin/orders/{id}/cancel"
```

---

### Task 6: Refund webhooks

**Files:**
- Modify: `gg-orders/src/main/java/gg/gaming/orders/payment/PaymentWebhookService.java`
- Test: `gg-orders/src/test/java/gg/gaming/orders/payment/PaymentWebhookServiceTest.java`

**Interfaces:**
- Consumes: `CancellationService.confirmRefund`/`failRefund` (Task 4); `OrderRepository.findByPaymentIntentId` (Task 2).
- Produces: handling for `charge.refunded` and `charge.refund.updated`.

**The trap:** for these events `data.object` is a **Charge** or **Refund**, not a PaymentIntent, and it does **not** reliably carry our `metadata.order_id` (charge metadata is not inherited from the PaymentIntent). Both objects do carry `payment_intent`, so resolve the order through `findByPaymentIntentId` instead. Using `orderIdOf` here would throw on every refund webhook.

- [ ] **Step 1: Write the failing tests**

```java
@Test
void aChargeRefundedWebhookConfirmsTheRefund() {
  Order order = givenOrder(99L, "pi_abc");
  String payload = chargeRefundedPayload("evt_1", "pi_abc");

  service.handle(payload, validSignature(payload));

  verify(cancellation).confirmRefund(99L);
}

@Test
void aFailedRefundUpdateFailsTheRefund() {
  givenOrder(99L, "pi_abc");
  String payload = refundUpdatedPayload("evt_2", "pi_abc", "failed");

  service.handle(payload, validSignature(payload));

  verify(cancellation).failRefund(eq(99L), anyString());
}

@Test
void aPendingRefundUpdateDoesNothing() {
  givenOrder(99L, "pi_abc");
  String payload = refundUpdatedPayload("evt_3", "pi_abc", "pending");

  service.handle(payload, validSignature(payload));

  verifyNoInteractions(cancellation);
}

@Test
void aDuplicateRefundWebhookIsANoOp() {
  givenOrder(99L, "pi_abc");
  when(events.existsByStripeEventId("evt_1")).thenReturn(true);

  String payload = chargeRefundedPayload("evt_1", "pi_abc");
  service.handle(payload, validSignature(payload));

  verifyNoInteractions(cancellation);
}

@Test
void aRefundForAnUnknownPaymentIntentIsIgnoredNotThrown() {
  String payload = chargeRefundedPayload("evt_9", "pi_unknown");

  service.handle(payload, validSignature(payload)); // must not throw — Stripe would retry forever

  verifyNoInteractions(cancellation);
}
```

- [ ] **Step 2: Run to verify they fail**

Run: `cd gg-orders && ./gradlew test --tests '*PaymentWebhookServiceTest*'`
Expected: FAIL — the new types fall through the ignore branch.

- [ ] **Step 3: Implement**

Add the constants and inject `CancellationService` + `OrderRepository`:

```java
  private static final String EVENT_REFUNDED = "charge.refunded";
  private static final String EVENT_REFUND_UPDATED = "charge.refund.updated";
```

Widen the type filter to include both, then branch before the existing PaymentIntent handling:

```java
    if (EVENT_REFUNDED.equals(type) || EVENT_REFUND_UPDATED.equals(type)) {
      handleRefund(payload, event, type);
      return;
    }
```

```java
  /**
   * Refund events carry a Charge or Refund in {@code data.object}, not a PaymentIntent — and its
   * metadata does not carry our order_id. Both objects expose {@code payment_intent}, so the order
   * is resolved by that instead.
   */
  private void handleRefund(String payload, Event event, String type) {
    JsonNode object = dataObject(payload, event.getId());
    String paymentIntentId = object.path("payment_intent").asText(null);
    if (paymentIntentId == null || paymentIntentId.isBlank()) {
      log.warn("refund webhook {} has no payment_intent — ignoring", event.getId());
      return;
    }

    Optional<Order> order = orders.findByPaymentIntentId(paymentIntentId);
    if (order.isEmpty()) {
      // Not one of ours (or a test-mode leftover). Acknowledge so Stripe stops retrying.
      log.warn("refund webhook {} references unknown PaymentIntent {}", event.getId(), paymentIntentId);
      return;
    }
    long orderId = order.get().getId();

    // charge.refunded means the refund succeeded. charge.refund.updated carries a status.
    String status = EVENT_REFUNDED.equals(type) ? "succeeded" : object.path("status").asText("");
    switch (status) {
      case "succeeded" -> cancellation.confirmRefund(orderId);
      case "failed", "canceled" -> cancellation.failRefund(orderId, "refund_" + status);
      default -> {
        log.info("refund webhook {} status={} — no transition", event.getId(), status);
        return; // don't record: a later terminal update carries a different event id anyway
      }
    }
    record(orderId, event, payload);
  }
```

Rename the existing `paymentIntentNode` to `dataObject` (same body — it reads `data.object` generically) and update its two call sites.

- [ ] **Step 4: Run the tests**

Run: `make orders-test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
cd gg-orders && ./gradlew spotlessApply
git add src/main/java/gg/gaming/orders/payment/PaymentWebhookService.java \
        src/test/java/gg/gaming/orders/payment/PaymentWebhookServiceTest.java
git commit -m "feat(orders): handle charge.refunded / charge.refund.updated webhooks"
```

---

### Task 7: Recovery for stuck refunds

**Files:**
- Modify: `gg-orders/src/main/java/gg/gaming/orders/saga/SagaRecoveryWorker.java`
- Test: `gg-orders/src/test/java/gg/gaming/orders/saga/SagaRecoveryWorkerTest.java`

**Interfaces:**
- Consumes: `CancellationService.reconcile` (Task 4); `OrderRepository.findIdsByStatusIn` (existing).
- Produces: nothing new.

- [ ] **Step 1: Write the failing test**

```java
@Test
void refundingOrdersAreReconciledNotResumed() {
  when(orders.findIdsByStatusIn(argThat(s -> s.contains(OrderStatus.REFUNDING))))
      .thenReturn(List.of(5L));

  worker.recoverStuckOrders();

  verify(cancellation).reconcile(5L);
  verify(saga, never()).recover(5L); // the checkout saga must not touch a refunding order
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `cd gg-orders && ./gradlew test --tests '*SagaRecoveryWorkerTest*'`
Expected: FAIL — `REFUNDING` is not in the scan and `cancellation` is not injected.

- [ ] **Step 3: Implement**

Inject `CancellationService`. Add a status-bearing projection to `OrderRepository` so the routing decision is made on real state rather than on which query returned the id:

```java
  /** Non-terminal orders and their statuses — the recovery worker's work set. */
  @Query("SELECT o.id AS id, o.status AS status FROM Order o WHERE o.status IN :statuses")
  List<IdAndStatus> findIdAndStatusByStatusIn(Collection<OrderStatus> statuses);

  /** Projection for {@link #findIdAndStatusByStatusIn(Collection)}. */
  interface IdAndStatus {
    long getId();

    OrderStatus getStatus();
  }
```

In the worker, scan the wider set and route:

```java
  private static final Set<OrderStatus> RECOVERABLE =
      EnumSet.of(OrderStatus.PENDING, OrderStatus.RESERVING, OrderStatus.PAYING,
                 OrderStatus.REFUNDING);

  // …inside recoverStuckOrders(), replacing the findIdsByStatusIn loop:
  for (OrderRepository.IdAndStatus row : orders.findIdAndStatusByStatusIn(RECOVERABLE)) {
    if (row.getStatus() == OrderStatus.REFUNDING) {
      cancellation.reconcile(row.getId());
    } else {
      saga.recover(row.getId());
    }
  }
```

Keep `findIdsByStatusIn` if other callers use it; otherwise remove it so there is one work-set query.

- [ ] **Step 4: Run the tests**

Run: `make orders-test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
cd gg-orders && ./gradlew spotlessApply
git add src/main/java/gg/gaming/orders/saga/SagaRecoveryWorker.java \
        src/test/java/gg/gaming/orders/saga/SagaRecoveryWorkerTest.java
git commit -m "feat(orders): reconcile stuck REFUNDING orders against Stripe"
```

---

### Task 8: Inventory RETURNED status and the return transition

**Files:**
- Create: `gg-inventory/migrations/000007_reservation_returned.up.sql`, `…down.sql`
- Modify: `gg-inventory/internal/inventory/model.go`, `gg-inventory/internal/inventory/repository.go`
- Modify: `gg-inventory/internal/postgres/repository.go:191-280`, `gg-inventory/internal/postgres/queries.go`
- Test: `gg-inventory/internal/postgres/repository_test.go`

**Interfaces:**
- Consumes: nothing from earlier tasks (independent of the Orders work).
- Produces: `inventory.ReservationReturned ReservationStatus = "RETURNED"`; `Repository.Return(ctx, reservationID) (*Reservation, error)`; `Repository.CommittedReservationIDsByOrder(ctx, orderID) ([]string, error)`.

**The trap:** the shared `transition` helper hardcodes `RESERVED` as the source status and always applies `-res.Quantity` to `reserved`. A return goes `COMMITTED → RETURNED` with `available += qty` and **`reserved` unchanged** — commit already decremented it. Reusing `transition` unmodified would corrupt the reserved count. Generalise it to take the source status and both deltas.

- [ ] **Step 1: Write the failing tests**

```go
func TestReturnMovesCommittedStockBackToAvailable(t *testing.T) {
	repo, ctx := newTestRepo(t)
	// available 10 → reserve 3 → available 7, reserved 3 → commit → available 7, reserved 0
	res := mustReserve(t, ctx, repo, orderID, productID, 3)
	mustCommit(t, ctx, repo, res.ReservationID)

	returned, err := repo.Return(ctx, res.ReservationID)
	require.NoError(t, err)
	require.Equal(t, inventory.ReservationReturned, returned.Status)

	stock, err := repo.GetStock(ctx, productID)
	require.NoError(t, err)
	require.Equal(t, 10, stock.Available)
	require.Equal(t, 0, stock.Reserved)
}

func TestReturnIsIdempotent(t *testing.T) {
	repo, ctx := newTestRepo(t)
	res := mustReserve(t, ctx, repo, orderID, productID, 3)
	mustCommit(t, ctx, repo, res.ReservationID)

	_, err := repo.Return(ctx, res.ReservationID)
	require.NoError(t, err)
	_, err = repo.Return(ctx, res.ReservationID)
	require.NoError(t, err, "second return must be a no-op, not an error")

	stock, _ := repo.GetStock(ctx, productID)
	require.Equal(t, 10, stock.Available, "stock must not be credited twice")
}

func TestReturnRejectsAReservationThatWasNeverCommitted(t *testing.T) {
	repo, ctx := newTestRepo(t)
	res := mustReserve(t, ctx, repo, orderID, productID, 3)

	_, err := repo.Return(ctx, res.ReservationID)
	require.ErrorIs(t, err, inventory.ErrInvalidTransition)
}

func TestReturnWritesAStockReturnedOutboxRow(t *testing.T) {
	repo, ctx := newTestRepo(t)
	res := mustReserve(t, ctx, repo, orderID, productID, 3)
	mustCommit(t, ctx, repo, res.ReservationID)

	_, err := repo.Return(ctx, res.ReservationID)
	require.NoError(t, err)
	require.Equal(t, 1, countOutboxByType(t, ctx, "StockReturned"))
}

func TestCommittedReservationIDsByOrder(t *testing.T) {
	repo, ctx := newTestRepo(t)
	res := mustReserve(t, ctx, repo, orderID, productID, 3)
	mustCommit(t, ctx, repo, res.ReservationID)

	ids, err := repo.CommittedReservationIDsByOrder(ctx, orderID)
	require.NoError(t, err)
	require.Equal(t, []string{res.ReservationID}, ids)
}
```

- [ ] **Step 2: Run to verify they fail**

Run: `cd gg-inventory && go test ./internal/postgres/...`
Expected: FAIL — `Return` and `ReservationReturned` undefined.

- [ ] **Step 3: Write the migration**

`000007_reservation_returned.up.sql`:

```sql
-- Cancellation compensation (ADR-023): a COMMITTED reservation can be RETURNED,
-- putting the stock back in the pool. Kept distinct from RELEASED so "never captured"
-- and "captured then given back" stay distinguishable in reservation history.
ALTER TABLE reservations DROP CONSTRAINT IF EXISTS reservations_status_check;
ALTER TABLE reservations ADD CONSTRAINT reservations_status_check
    CHECK (status IN ('RESERVED','COMMITTED','RELEASED','EXPIRED','RETURNED'));
```

`000007_reservation_returned.down.sql`:

```sql
ALTER TABLE reservations DROP CONSTRAINT IF EXISTS reservations_status_check;
ALTER TABLE reservations ADD CONSTRAINT reservations_status_check
    CHECK (status IN ('RESERVED','COMMITTED','RELEASED','EXPIRED'));
```

Confirm the constraint name with `\d reservations` before relying on it.

- [ ] **Step 4: Add the status constant and the port method**

`model.go`:

```go
	ReservationReturned  ReservationStatus = "RETURNED"
```

`repository.go` (interface):

```go
	// Return transitions a COMMITTED reservation to RETURNED (available += qty, reserved
	// unchanged — Commit already decremented it) and writes a StockReturned outbox event.
	// Drives cancellation compensation. Idempotent: returning an already RETURNED
	// reservation is a no-op success.
	Return(ctx context.Context, reservationID string) (*Reservation, error)

	// CommittedReservationIDsByOrder returns the reservation ids still COMMITTED for an
	// order — the set to return when its OrderCancelled event arrives.
	CommittedReservationIDsByOrder(ctx context.Context, orderID int64) ([]string, error)
```

- [ ] **Step 5: Generalise `transition` and implement `Return`**

Change the helper's signature from `(…, target ReservationStatus, returnToAvailable bool, …)` to explicit source and deltas:

```go
func (r *Repository) transition(
	ctx context.Context,
	reservationID string,
	from, target inventory.ReservationStatus,
	dAvail, dReserved int, // multiplied by the reservation quantity
	eventType, topic string,
) (*inventory.Reservation, error) {
```

Inside, replace the hardcoded guard and deltas:

```go
	if res.Status == target {
		return res, nil // idempotent no-op
	}
	if res.Status != from {
		return nil, fmt.Errorf("%w: %s -> %s", inventory.ErrInvalidTransition, res.Status, target)
	}

	if err := r.applyStockDelta(ctx, tx, res.ProductID,
		dAvail*res.Quantity, dReserved*res.Quantity); err != nil {
		return nil, err
	}
```

Update the three existing callers to pass the source status and deltas explicitly:

```go
// Commit: reserved -= qty (the goods leave the pool).
return r.transition(ctx, reservationID, inventory.ReservationReserved,
	inventory.ReservationCommitted, 0, -1, eventStockCommitted, topicStockCommitted)

// Release: available += qty, reserved -= qty.
return r.transition(ctx, reservationID, inventory.ReservationReserved,
	inventory.ReservationReleased, 1, -1, eventStockReleased, topicStockReleased)

// Expire: same stock effect as Release.
return r.transition(ctx, reservationID, inventory.ReservationReserved,
	inventory.ReservationExpired, 1, -1, eventStockExpired, topicStockReleased)
```

Add `Return` and the new query:

```go
// Return is cancellation's compensation for a committed reservation: the goods come back
// into the pool. reserved is untouched — Commit already decremented it.
func (r *Repository) Return(ctx context.Context, reservationID string) (*inventory.Reservation, error) {
	return r.transition(ctx, reservationID, inventory.ReservationCommitted,
		inventory.ReservationReturned, 1, 0, eventStockReturned, topicStockReleased)
}

func (r *Repository) CommittedReservationIDsByOrder(ctx context.Context, orderID int64) ([]string, error) {
	return r.reservationIDs(ctx, queryCommittedReservationIDsByOrder, orderID)
}
```

Extract the existing `ReservationIDsByOrder` row-scanning loop into a shared `reservationIDs(ctx, query, orderID)` helper and have both call it.

In `queries.go`:

```go
	// COMMITTED reservations of an order — the set to return when its OrderCancelled
	// event arrives. Already-returned rows are excluded, so a redelivery is a no-op.
	queryCommittedReservationIDsByOrder = `
		SELECT reservation_id::text
		FROM reservations
		WHERE order_id = $1 AND status = 'COMMITTED'`
```

Add the event-type constant `eventStockReturned = "StockReturned"` beside the existing ones.

- [ ] **Step 6: Run the tests**

Run: `make inventory-test`
Expected: PASS.

- [ ] **Step 7: Commit**

```bash
git add gg-inventory/migrations/000007_* gg-inventory/internal/
git commit -m "feat(inventory): RETURNED reservation status + Return transition"
```

---

### Task 9: ReturnOrder service operation

**Files:**
- Modify: `gg-inventory/internal/inventory/service.go`
- Test: `gg-inventory/internal/inventory/service_test.go`

**Interfaces:**
- Consumes: `Repository.Return`, `Repository.CommittedReservationIDsByOrder` (Task 8).
- Produces: `Service.ReturnOrder(ctx, orderID) error`.

`applyToOrder` is hardcoded to `ReservationIDsByOrder`, so it needs the id-source parameterised.

- [ ] **Step 1: Write the failing tests**

```go
func TestReturnOrderReturnsEveryCommittedReservation(t *testing.T) {
	repo := &fakeRepo{committedByOrder: map[int64][]string{42: {"r1", "r2"}}}
	svc := inventory.NewService(repo, testLogger())

	require.NoError(t, svc.ReturnOrder(context.Background(), 42))
	require.Equal(t, []string{"r1", "r2"}, repo.returned)
}

func TestReturnOrderIsANoOpWhenNothingIsCommitted(t *testing.T) {
	repo := &fakeRepo{committedByOrder: map[int64][]string{}}
	svc := inventory.NewService(repo, testLogger())

	require.NoError(t, svc.ReturnOrder(context.Background(), 42))
	require.Empty(t, repo.returned)
}

func TestReturnOrderRejectsANonPositiveOrderID(t *testing.T) {
	svc := inventory.NewService(&fakeRepo{}, testLogger())
	require.ErrorIs(t, svc.ReturnOrder(context.Background(), 0), inventory.ErrInvalidRequest)
}
```

- [ ] **Step 2: Run to verify they fail**

Run: `cd gg-inventory && go test ./internal/inventory/...`
Expected: FAIL — `ReturnOrder` undefined.

- [ ] **Step 3: Implement**

Parameterise `applyToOrder` with the id source, then:

```go
// ReturnOrder returns every still-COMMITTED reservation of an order to the pool (driven by
// OrderCancelled). Idempotent: a redelivery finds nothing COMMITTED and is a no-op.
func (s *Service) ReturnOrder(ctx context.Context, orderID int64) error {
	return s.applyToOrder(ctx, orderID, s.repo.CommittedReservationIDsByOrder, s.repo.Return)
}
```

Update `CommitOrder` and `ReleaseOrder` to pass `s.repo.ReservationIDsByOrder` as their id source.

- [ ] **Step 4: Run the tests**

Run: `make inventory-test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add gg-inventory/internal/inventory/
git commit -m "feat(inventory): ReturnOrder — return an order's committed stock"
```

---

### Task 10: Consume OrderCancelled

**Files:**
- Modify: `gg-inventory/internal/events/consumer.go:18-19,151,168-171`
- Test: `gg-inventory/internal/events/consumer_test.go`

**Interfaces:**
- Consumes: `Service.ReturnOrder` (Task 9); the `OrderCancelled` event emitted in Task 4.
- Produces: nothing new.

- [ ] **Step 1: Write the failing tests**

```go
func TestOrderCancelledReturnsTheOrdersStock(t *testing.T) {
	handler := &fakeHandler{}
	c := newTestConsumer(t, handler)

	require.NoError(t, c.Process(ctx, recordFor(`{
		"event_id":"e1","event_type":"OrderCancelled","aggregate_id":42,
		"payload":{"order_id":42,"reason":"damaged"}}`)))

	require.Equal(t, []int64{42}, handler.returnedOrders)
}

func TestDuplicateOrderCancelledIsSkipped(t *testing.T) {
	handler := &fakeHandler{}
	c := newTestConsumer(t, handler)
	rec := recordFor(`{"event_id":"e1","event_type":"OrderCancelled","aggregate_id":42}`)

	require.NoError(t, c.Process(ctx, rec))
	require.NoError(t, c.Process(ctx, rec))

	require.Len(t, handler.returnedOrders, 1, "dedup must prevent a second stock return")
}
```

- [ ] **Step 2: Run to verify they fail**

Run: `cd gg-inventory && go test ./internal/events/...`
Expected: FAIL — the type is filtered out at the `env.EventType != …` guard, so nothing is returned.

- [ ] **Step 3: Implement**

Add the constant, widen the filter, extend the switch, and add `ReturnOrder` to the handler interface:

```go
	eventOrderCancelled = "OrderCancelled"
```

```go
	if env.EventType != eventOrderConfirmed &&
		env.EventType != eventOrderFailed &&
		env.EventType != eventOrderCancelled {
		return nil
	}
```

```go
	case eventOrderCancelled:
		err = c.handler.ReturnOrder(ctx, env.AggregateID)
```

- [ ] **Step 4: Run the tests**

Run: `make inventory-test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add gg-inventory/internal/events/
git commit -m "feat(inventory): consume OrderCancelled and return committed stock"
```

---

### Task 11: Admin console cancel UI

**Files:**
- Modify: `gg-storefront/apps/admin/lib/orders/admin-client.ts:11-17`
- Modify: `gg-storefront/apps/admin/components/admin/order-status-badge.tsx`
- Create: `gg-storefront/apps/admin/lib/actions/orders.ts`
- Create: `gg-storefront/apps/admin/components/admin/cancel-order-button.tsx`
- Modify: `gg-storefront/apps/admin/app/(admin)/orders/[id]/page.tsx`

**Interfaces:**
- Consumes: `POST /admin/orders/{id}/cancel` (Task 5).
- Produces: `cancelOrder(id: number, reason: string)` in both the client and the actions module.

Read `gg-gaming-design-system/` before writing any markup, and follow the existing `DeleteProductButton` + `lib/actions/products.ts` pattern.

- [ ] **Step 1: Extend the status union and the badge**

`admin-client.ts`:

```ts
export type OrderStatus =
  | "PENDING"
  | "RESERVING"
  | "PAYING"
  | "CONFIRMED"
  | "FAILED"
  | "REFUNDING"
  | "CANCELLED";
```

`order-status-badge.tsx` — add to `VARIANT`:

```ts
  REFUNDING: "pending",
  CANCELLED: "neutral",
```

- [ ] **Step 2: Add the client call**

In `admin-client.ts`, following the existing `restock` mutation in the inventory client:

```ts
/** Admin cancel: refunds the order in full and returns its stock. */
export async function cancelOrder(id: number, reason: string): Promise<void> {
  const res = await fetch(`${BASE_URL}/admin/orders/${id}/cancel`, {
    method: "POST",
    cache: "no-store",
    headers: {
      "Content-Type": "application/json",
      Accept: "application/json",
      ...(await adminHeaders()),
    },
    body: JSON.stringify({ reason }),
  });
  if (!res.ok) throw new Error(`orders cancel ${id} → ${res.status}`);
}
```

- [ ] **Step 3: Add the server action**

`lib/actions/orders.ts`:

```ts
"use server";

import { revalidatePath } from "next/cache";
import { cancelOrder as cancelOrderRequest } from "@/lib/orders/admin-client";

export async function cancelOrderAction(
  id: number,
  reason: string,
): Promise<{ ok: true } | { ok: false; error: string }> {
  const trimmed = reason.trim();
  if (!trimmed) return { ok: false, error: "A reason is required." };

  try {
    await cancelOrderRequest(id, trimmed);
  } catch {
    return { ok: false, error: "Couldn't cancel the order — the refund was not submitted." };
  }
  revalidatePath(`/orders/${id}`);
  revalidatePath("/orders");
  return { ok: true };
}
```

- [ ] **Step 4: Build the confirm panel**

`cancel-order-button.tsx` — a client component. **No `window.confirm`** (it blocks the browser automation used for verification).

```tsx
"use client";

import { useState, useTransition } from "react";
import { cancelOrderAction } from "@/lib/actions/orders";
import { formatCents } from "@/lib/format";

// Two-step destructive action, matching DeleteProductButton: the collapsed button
// arms an inline panel rather than firing the refund on first click.
export function CancelOrderButton({
  orderId,
  totalCents,
  currency,
}: {
  orderId: number;
  totalCents: number;
  currency: string;
}) {
  const [open, setOpen] = useState(false);
  const [reason, setReason] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [pending, startTransition] = useTransition();

  if (!open) {
    return (
      <button
        type="button"
        onClick={() => setOpen(true)}
        className="border border-danger/60 px-4 py-2 font-display text-[11px] font-semibold uppercase tracking-[0.1em] text-danger transition-colors hover:bg-danger/10 clip-cyber-btn"
      >
        Cancel &amp; refund
      </button>
    );
  }

  const submit = () => {
    setError(null);
    startTransition(async () => {
      const result = await cancelOrderAction(orderId, reason);
      if (result.ok) setOpen(false);
      else setError(result.error);
    });
  };

  return (
    <div className="w-full border border-danger/40 bg-danger/5 p-4">
      <p className="font-body text-[13px] text-fg-1">
        Refund {formatCents(totalCents, currency)} to the customer&apos;s card and return the
        stock. This cannot be undone.
      </p>
      <textarea
        value={reason}
        onChange={(e) => setReason(e.target.value)}
        placeholder="Reason (required)"
        rows={2}
        className="mt-3 w-full border border-border bg-surface px-3 py-2 font-body text-[13px] text-fg-1 placeholder:text-fg-3"
      />
      {error && <p className="mt-2 font-body text-[12px] text-danger">{error}</p>}
      <div className="mt-3 flex gap-2">
        <button
          type="button"
          onClick={submit}
          disabled={pending || !reason.trim()}
          className="border border-danger bg-danger/10 px-4 py-2 font-display text-[11px] font-semibold uppercase tracking-[0.1em] text-danger transition-colors hover:bg-danger/20 disabled:opacity-40 clip-cyber-btn"
        >
          {pending ? "Refunding…" : "Confirm refund"}
        </button>
        <button
          type="button"
          onClick={() => setOpen(false)}
          disabled={pending}
          className="border border-border-strong px-4 py-2 font-display text-[11px] font-semibold uppercase tracking-[0.1em] text-fg-2 transition-colors hover:text-fg-1 disabled:opacity-40 clip-cyber-btn"
        >
          Keep order
        </button>
      </div>
    </div>
  );
}
```

Check the danger/border token names against `apps/admin/app/globals.css` before writing — use whatever that file actually defines.

- [ ] **Step 5: Wire it into the order detail page**

In `app/(admin)/orders/[id]/page.tsx`, beside the status badge:

```tsx
{order.status === "CONFIRMED" && (
  <CancelOrderButton
    orderId={order.id}
    totalCents={order.total_cents}
    currency={order.currency}
  />
)}
{order.status === "REFUNDING" && (
  <p className="font-body text-[12px] text-warning">
    Refund in progress — waiting for Stripe to confirm.
  </p>
)}
```

- [ ] **Step 6: Verify**

Run: `cd gg-storefront && pnpm check-types && pnpm build --filter=admin`
Expected: both pass.

- [ ] **Step 7: Commit**

```bash
git add gg-storefront/apps/admin/
git commit -m "feat(admin): cancel & refund an order from the console"
```

---

### Task 12: ADR-023 and live verification

**Files:**
- Modify: `gg-docs/06-decision-log.md`
- Modify: `gg-docs/05-roadmap.md` (Phase 5 admin dashboard entry)

- [ ] **Step 1: Write ADR-023**

Append to the decision log, following the existing ADR format (Status / Date / Context / Decision / Consequences / Alternatives considered). Record: cancellation as saga compensation; webhook-authoritative refunds extending ADR-020; `CONFIRMED` losing terminal status and the `checkoutSettled` / `isTerminal` split; the `RETURNED` reservation status and why it is distinct from `RELEASED`; full-refund-only with partial refunds deferred. Under alternatives: synchronous refund (rejected — contradicts ADR-020) and reusing the admin restock endpoint (rejected — conflates operator restock with saga compensation).

- [ ] **Step 2: Bring the stack up**

Run: `make up`
Expected: all containers healthy, migrations applied (Orders `V5`, Inventory `000007`).

- [ ] **Step 3: Verify the guard rails by curl**

```bash
# 403 without the admin role
curl -s -o /dev/null -w "%{http_code}\n" -X POST localhost:8083/admin/orders/1/cancel \
  -H 'Content-Type: application/json' -d '{"reason":"test"}'
# 409 for a non-CONFIRMED order (use a known PENDING/FAILED id)
curl -s -o /dev/null -w "%{http_code}\n" -X POST localhost:8083/admin/orders/1/cancel \
  -H 'X-User-Roles: admin' -H 'X-User-Id: admin' \
  -H 'Content-Type: application/json' -d '{"reason":"test"}'
```

Expected: `403`, then `409`.

- [ ] **Step 4: Run the full live demo**

Place and confirm a test-mode order in the storefront (card `4242 4242 4242 4242`), note the product's `available`, then cancel it in the admin console. Verify, in order:

1. The order moves `CONFIRMED → REFUNDING → CANCELLED` (page reflects it after the webhook).
2. A refund appears in the Stripe dashboard.
3. Kafka UI shows `OrderCancelled` on `orders.order-created`, then `StockReturned` on `inventory.stock-released`.
4. `available` is back to its pre-order value, and `reserved` is unchanged.
5. The reservation row reads `RETURNED` (pgweb → inventory bookmark).

**Blocker to expect:** this needs Stripe test-mode webhooks reaching the local Orders service. Reuse whatever the existing payment flow uses; if that is a manual `stripe listen --forward-to localhost:8083/webhooks/stripe` session, the user must start it.

- [ ] **Step 5: Commit**

```bash
git add gg-docs/
git commit -m "docs: ADR-023 — order cancellation as saga compensation"
```

---

## Self-Review

**Spec coverage:**

| Spec section | Task |
|---|---|
| `REFUNDING` / `CANCELLED`, predicate split | 1 |
| Schema (`refund_id`, `cancelled_at`, `cancellation_reason`, `cancelled_by`) | 2 |
| Stripe refund submission, idempotency key | 3 |
| Cancel flow, revert-on-failure, `OrderCancelled` atomic emit | 4 |
| `POST /admin/orders/{id}/cancel` + status codes | 5 |
| Refund webhooks + `payment_events` dedup | 6 |
| Recovery reconcile for `REFUNDING` | 7 |
| `RETURNED` status, `COMMITTED → RETURNED` | 8 |
| `ReturnOrder` | 9 |
| Consumer handles `OrderCancelled` | 10 |
| Badge, button, server action | 11 |
| ADR-023, live demo | 12 |

**Two spec details that gained implementation weight during planning:**

1. The spec said refund webhooks resolve the order — it did not say *how*. Task 6 resolves by `payment_intent`, not `metadata.order_id`, because `data.object` for these events is a Charge/Refund whose metadata is not inherited from the PaymentIntent. Following the existing `orderIdOf` path would throw on every refund webhook.
2. The spec did not mention `idx_orders_status_created`, a partial index defined as `status NOT IN ('CONFIRMED','FAILED')`. Task 2 rebuilds it to exclude `CANCELLED` while keeping `REFUNDING` in the recovery worker's work set.

**Type consistency:** `RefundResult(id, status)` (Task 3) is used with `.id()` / `.status()` in Task 4. `ReservationReturned` (Task 8) is referenced by name in Tasks 8–10. `cancelOrder` is the client function and `cancelOrderAction` the server action (Task 11) — deliberately distinct names, since the component imports only the latter.

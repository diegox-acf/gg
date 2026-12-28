# Order cancellation with Stripe refunds — design

**Date:** 2026-08-09
**Status:** Approved, not yet implemented
**Phase:** 5 — admin console, Milestone 2 (write operations)
**Related:** ADR-018 (saga), ADR-020 (async payment), ADR-021 (Stripe Elements), ADR-022 (admin RBAC)

## Problem

The admin console can create, edit and delete products and restock inventory, but it
cannot undo a completed purchase. A confirmed order is a dead end: `CONFIRMED` is a
terminal state with no outgoing transitions (`SagaOrchestrator.ALLOWED`), the customer's
card has been charged, and the stock has left the pool permanently — Inventory's
`COMMITTED` reservation status has no reverse transition.

Cancelling a confirmed order is therefore not a status update. It is a **compensating
saga** over a saga that already completed: refund the money, return the stock, and do
both exactly once even when webhooks arrive late, twice, or not at all.

## Scope

**In scope:** admin-initiated cancellation of `CONFIRMED` orders, full refund of the
order total via Stripe, return of all committed stock, and the admin UI to drive it.

**Out of scope, deliberately:**

- **Partial refunds / per-line returns.** A genuinely different feature — the order stays
  partly live, stock returns per line, and the terminal state is no longer `CANCELLED`.
  Deferred until there is a reason for it.
- **Cancelling in-flight orders** (`PENDING` / `RESERVING` / `PAYING`). Already covered:
  `SagaRecoveryWorker` resumes stalled sagas and the Inventory TTL sweeper expires
  abandoned reservations. Cancelling a `PAYING` order would also race the customer's
  in-browser card confirmation.
- **Customer-initiated cancellation.** Admin-only, consistent with ADR-022.
- **Audit logging.** The remaining Milestone 2 item; it gets its own spec. The cancel
  reason and actor recorded here are what that spec will build on.

## State machine

Two new `OrderStatus` values: `REFUNDING` and `CANCELLED`.

```
CONFIRMED  → REFUNDING    admin requested cancellation; refund submitted to Stripe
REFUNDING  → CANCELLED    refund succeeded (webhook) — terminal
REFUNDING  → CONFIRMED    refund failed; the order is intact and the admin may retry
```

### `CONFIRMED` is no longer terminal

`SagaOrchestrator.isTerminal()` currently serves two unrelated purposes, and they must be
separated before `CONFIRMED` gains an outgoing edge:

| Predicate | Members | Used by |
|---|---|---|
| `checkoutSettled()` | `CONFIRMED`, `FAILED`, `REFUNDING`, `CANCELLED` | `begin()`, `confirmPayment()`, `failPayment()` — the checkout saga is over; re-entry is a no-op |
| `isTerminal()` | `FAILED`, `CANCELLED` | recovery scans, reporting — nothing further will happen |

The case this protects against: a late `payment_intent.succeeded` arriving while the order
is `REFUNDING`. Under `checkoutSettled()` it stays a logged no-op instead of dragging a
refunding order back to `CONFIRMED`.

### Core invariant

**Stock returns exactly once, on entry to `CANCELLED`.** The `OrderCancelled` outbox row is
written in the same transaction as the `CANCELLED` transition (ADR-006). A failed refund
reverts to `CONFIRMED` with stock untouched, so there is never a window where the goods are
back in the pool but the customer's money is not.

## Orders service

### API

`POST /admin/orders/{id}/cancel`, body `{"reason": "<required, non-empty>"}`, behind the
existing `AdminAccessInterceptor` on `/admin/**` (403 without `admin` in `X-User-Roles`).

| Condition | Response |
|---|---|
| order is `CONFIRMED` | 200, order in `REFUNDING` |
| order is `REFUNDING` or `CANCELLED` | 200, unchanged — idempotent |
| order is `PENDING` / `RESERVING` / `PAYING` / `FAILED` | 409 |
| unknown id | 404 |
| blank reason | 400 |

### Schema (Flyway `V{n}__order_cancellation.sql`)

Added to `orders`: `refund_id VARCHAR`, `cancelled_at TIMESTAMPTZ`,
`cancellation_reason VARCHAR`, `cancelled_by VARCHAR` (the admin's user id, from
`X-User-Id`).

### Flow

1. **Transaction:** load order, guard `CONFIRMED`, set `REFUNDING` + reason + actor. No
   event yet — nothing has happened at Stripe.
2. **Outside any transaction:** `refunds.create(payment_intent=…)` with idempotency key
   `refund-order-{id}`. Stripe's own idempotency makes a retried request safe.
3. **Transaction:** persist `refund_id`.
4. **Webhook `charge.refunded`** → `confirmRefund()`: transition to `CANCELLED`, set
   `cancelled_at`, and write the `OrderCancelled` outbox row **atomically**.
5. **Refund failed** (`charge.refund.updated` with `status=failed`) → `failRefund()`:
   revert to `CONFIRMED`, log the reason. The admin may retry.

If Stripe **refuses** the refund at step 2 (4xx), the order also reverts to `CONFIRMED` — no
refund was created, so no webhook will ever arrive. Any other gateway error (timeout, 5xx,
409, 429) leaves the outcome **unknown**: the refund may exist, so the order stays `REFUNDING`
and the webhook or the recovery worker settles it.

Webhook dedup reuses the existing `payment_events` table: `stripe_event_id` is `UNIQUE`, so
a duplicate delivery violates the constraint and is swallowed (ADR-020). `PaymentWebhookService`
gains the two new event types; the controller is unchanged.

### Recovery

`SagaRecoveryWorker` adds `REFUNDING` to its scan. For an order stuck there past the
threshold it polls Stripe for the refund's status and applies the matching transition —
`succeeded` → `confirmRefund()`, `failed`/`canceled` → `failRefund()`, anything else left
alone. This is the same missed-webhook fallback D3 already implements for `PAYING`.

If no `refund_id` was persisted (crash, or an unknown outcome at step 2), it first looks the
refund up at Stripe by PaymentIntent and attempt number, and only re-submits — same idempotency
key — if there is none. The key alone isn't enough: Stripe replays a stored `500`, and may drop
the key after 24h. A refusal at this point reverts the order to `CONFIRMED`.

### Event

`OrderCancelled` on the existing `orders.order-created` topic — no new topic, following the
`StockRestocked` precedent. Payload matches the existing terminal-event shape
(`order_id`, `order_number`, `user_id`, `status`, `total_cents`, `currency`, `occurred_at`)
plus `reason`.

## Inventory service

- New `ReservationStatus` **`RETURNED`**.
- New repository operation: `COMMITTED → RETURNED`, `available += qty`. Mirrors `Release`
  (`RESERVED → RELEASED`). Idempotent — returning an already-`RETURNED` reservation is a
  no-op success, so a redelivered `OrderCancelled` cannot double-credit stock.
- `ReturnOrder(orderId)` in the service layer returns every still-`COMMITTED` reservation
  of an order, matching `CommitOrder` / `ReleaseOrder`.
- The consumer handles `OrderCancelled` alongside `OrderConfirmed` / `OrderFailed`, with
  the existing `consumed_events` dedup and DLQ behaviour.
- Emits `StockReturned` on the existing `inventory.stock-released` topic.
- Migration for the new status value (and its `CHECK` constraint, if present).

Keeping `RETURNED` distinct from `RELEASED` preserves the difference between "never
captured" and "captured, then given back" when reading reservation history.

## Admin UI

- **`OrderStatusBadge`**: `REFUNDING → "pending"` (amber, pulsing — in flight),
  `CANCELLED → "neutral"`. Both variants already exist in `@gg/ui`; no shared-package change.
- **`CancelOrderButton`** (client component) on the order detail page, rendered only when
  `status === "CONFIRMED"`. Opens an **inline confirm panel** — not `window.confirm`, which
  blocks the browser automation used for verification — with a required reason textarea and
  the refund amount stated explicitly ("Refund $1,247.98 to the customer's card"). Follows
  the existing `DeleteProductButton` pattern.
- **`lib/actions/orders.ts`** (new, mirroring `products.ts`): `cancelOrder()` server action
  → `cancelOrder()` in the orders admin client → `revalidatePath`.
- While `REFUNDING`, the button is replaced by a "Refund in progress" note — the webhook has
  not landed yet.
- The orders list status filter picks up both new statuses.

## Testing

**Orders (unit):**
- Transition guard table: cancel rejected from `PENDING`, `RESERVING`, `PAYING`, `FAILED`,
  and a second cancel from `CANCELLED`.
- A `payment_intent.succeeded` arriving during `REFUNDING` is a no-op.
- Refund failure reverts to `CONFIRMED`; gateway error at submit-time likewise.
- Webhook dedup on repeated `stripe_event_id`.
- Recovery reconcile for each Stripe refund status.

**Orders (Testcontainers):** the cancel-confirm transaction writes status and the
`OrderCancelled` outbox row atomically.

**Inventory (Go):** `COMMITTED → RETURNED` stock math; re-consume idempotency; consumer
dedup.

**Live demo (exit criterion):** place and confirm a real test-mode order → cancel it in the
console → observe the refund in Stripe, the webhook driving `CANCELLED`, the
`OrderCancelled` → `StockReturned` chain in Kafka UI, and `available` back at its
pre-order value.

## Risks

- **Webhook delivery to localhost.** The refund path cannot be verified end-to-end without
  Stripe test-mode webhooks reaching the local Orders service. The existing payment flow
  already solved this; reuse its mechanism. If that turns out to be a manual `stripe listen`
  session, the live demo needs the user at the keyboard.
- **`CONFIRMED` losing terminal status** touches the checkout saga's re-entry guards. The
  predicate split is the mitigation, and the late-webhook tests are what prove it.

## ADR-023

To be written alongside the implementation, recording: cancellation as saga compensation;
webhook-authoritative refunds (extending ADR-020 rather than superseding it); the
`CONFIRMED`-is-not-terminal change and the two-predicate split; the `RETURNED` reservation
status; and full-refund-only with partial refunds explicitly deferred.

# 02 — Business Logic and Use Cases

## Domain overview

The platform sells gaming PC components and peripherals. The domain divides into six bounded contexts, each owned by exactly one service. Services never reach into each other's data.

| Bounded context | Service (MVP) | Responsibilities |
|---|---|---|
| Catalog | Catalog | Products, categories, specs, images, prices |
| Identity | Keycloak | Users, credentials, JWT issuance |
| Cart | Next.js BFF + Redis | Session carts, pricing summary |
| Ordering | Orders | Order lifecycle, saga orchestration |
| Stock | Inventory | Stock levels, reservations, commits, releases |
| Payments | Orders | Stripe integration, capture, refunds |

Later bounded contexts (Notifications, Search, Reviews, Recommendations) are deferred.

## Domain entities (MVP)

Full column-level schema is in [09](./09-data-model.md). This section is the conceptual summary.

### Product
Owned by Catalog (`gg_catalog`). Holds SKU, name, brand, category, specs (JSONB), price in cents, and a `stock_status` display hint. The hint is seeded or set by an admin: Inventory does not update it.

### Category
Owned by Catalog. Single-level tree. ID is a slug string (`'gpus'`, `'cpus'`).

### User
Owned by Identity (Keycloak — external). Services never store user credentials or PII. Downstream services receive `user_id` (the JWT `sub` claim) as a plain string — no foreign key in any service DB.

### Cart
Lives in Redis. Not a database table. Keyed by session ID (guest) or user ID (authenticated).
- Value: `[{product_id, quantity, unit_price_cents_at_add_time}]`
- TTL: 7 days (guest), 90 days (authenticated)

### Order
Owned by Orders (`gg_orders`). Status machine: `PENDING → RESERVING → PAYING → CONFIRMED / FAILED`, then `CONFIRMED → REFUNDING → CANCELLED` if an admin cancels it (ADR-023). Price snapshot and shipping address are stored at creation time and never mutated. Companion tables: `order_line_items`, `outbox`, `payment_events`, `idempotency_keys`.

### Stock / Reservation
Owned by Inventory (`gg_inventory`). `stock` holds available/reserved counts with an optimistic-lock `version` column. `reservations` holds per-order-per-product reservations with a 15-minute TTL. Companion table: `outbox`.

### Payment
Not an entity of its own. Payment state is tracked via `orders.payment_intent_id` and the `payment_events` audit table (one row per Stripe webhook received).

## Actors

- **Guest** — unauthenticated visitor, can browse and add to cart
- **Shopper** — authenticated user, can check out
- **System** — background processes (saga orchestrator, outbox publisher, reservation expiry)
- **Admin** — manages products and stock, cancels and refunds orders, in the admin console
- **Operator** — you, via Grafana

## Use cases (MVP)

### UC-01: Browse catalog
**Actor:** Guest or Shopper.
**Flow:**
1. User visits storefront; Next.js server-renders landing page with featured products (REST call to Catalog `GET /products`).
2. User navigates to category; paginated product list loads.
3. User opens product detail page; Next.js renders full specs and image gallery.

**Non-functional:** Product list should render server-side within the target in [04](./04-scalability-and-nfr.md).

### UC-02: Register and log in
**Actor:** Guest → Shopper.
**Flow:**
1. User fills in our own sign-up form; the storefront creates the account in Keycloak.
2. User signs in with our own form; the storefront exchanges the credentials for tokens at Keycloak (ADR-017).
3. The storefront sets an HTTP-only session cookie. The browser never sees the tokens.

**Out of scope for MVP:** Social login, MFA, email verification (rely on IdP defaults).

### UC-03: Add to cart
**Actor:** Guest or Shopper.
**Flow:**
1. User clicks "Add to cart" on product page.
2. A Server Action fetches the product from Catalog (for current price), updates Redis cart.
3. Cart badge updates.

**Edge cases:**
- Product price changed since cart was populated → store price at add-time, surface delta at checkout.
- Product discontinued → mark line item as unavailable, exclude from checkout total.

### UC-04: View and edit cart
Standard. Quantity changes recompute line totals client-side; authoritative pricing happens at checkout.

### UC-05: Checkout — happy path
**Actor:** Shopper (authenticated).
**Flow (orchestrated by Orders saga):**

```
1. Shopper submits checkout with shipping address.
2. BFF validates session, calls Orders.CreateOrder(cart_snapshot, address, idempotency_key).
3. Orders:
   a. Starts DB transaction.
   b. Re-fetches current prices from Catalog (REST) — authoritative pricing.
   c. Writes Order row (status=PENDING) + outbox event OrderPlaced.
   d. Commits transaction.
4. Outbox poller publishes OrderPlaced to Kafka (`orders.order-created`).
5. Orders saga picks up internal state, transitions to RESERVING.
6. Orders calls Inventory `POST /reservations` (with order_id, items, idempotency_key) over REST.
7. Inventory:
   a. For each line item: decrement available, increment reserved, insert reservation row with 15min expiry.
   b. Returns reservation_id.
8. Orders transitions to PAYING.
9. Orders creates a Stripe PaymentIntent (idempotency key from the order id) and returns its client
   secret. The browser confirms the card with Stripe Elements (ADR-021).
10. Stripe webhook fires → `POST /webhooks/stripe` in Orders service.
11. On payment_intent.succeeded:
    a. Orders transitions to CONFIRMED, writes outbox event OrderConfirmed.
    b. Inventory consumes OrderConfirmed, commits reservation (decrements reserved, no change to available since it was already decremented).
12. User sees confirmation page with order number.
```

**Sequence diagram — happy path:**

```mermaid
sequenceDiagram
    actor Shopper
    participant BFF
    participant Orders
    participant Catalog
    participant Inventory
    participant Stripe
    participant Kafka

    Shopper->>BFF: submit checkout (cart, address)
    BFF->>Orders: CreateOrder(cart_snapshot, address, idempotency_key)

    Orders->>Catalog: GetProductsByIds(ids) [authoritative prices]
    Catalog-->>Orders: products[]

    Orders->>Orders: write Order(PENDING) + outbox in one transaction

    Note over Orders: Outbox poller publishes OrderPlaced → Kafka
    Note over Orders: Saga transitions → RESERVING

    Orders->>Inventory: Reserve(order_id, items, idempotency_key)
    Inventory->>Inventory: decrement available, insert reservation (15 min TTL)
    Inventory-->>Orders: reservation_id

    Note over Orders: Saga transitions → PAYING

    Orders->>Stripe: create PaymentIntent (idempotency key from the order id)
    Stripe-->>Orders: client_secret
    Orders-->>BFF: order + client_secret
    BFF-->>Shopper: card form
    Shopper->>Stripe: confirm the card (Stripe Elements)

    Stripe->>Orders: payment_intent.succeeded webhook (POST /webhooks/stripe)

    Note over Orders: Saga transitions → CONFIRMED
    Orders->>Orders: write outbox: OrderConfirmed
    Orders->>Kafka: publish OrderConfirmed

    Kafka->>Inventory: consume OrderConfirmed
    Inventory->>Inventory: commit reservation

    BFF->>Shopper: confirmation page + order number
```

### UC-06: Checkout — failure paths (compensations)

**Insufficient stock:**
- Inventory answers 409.
- Orders transitions to FAILED, no payment attempted, no compensation needed (reservation never succeeded).
- User sees "One or more items are no longer available" with updated cart state.

**Payment declined:**
- Stripe returns card_declined.
- Orders closes the payment at Stripe, then transitions to FAILED and publishes OrderFailed (ADR-027).
- Inventory consumes OrderFailed, releases reservation (decrements reserved, re-increments available).
- User sees error, can retry with a different payment method, which creates a new order.

**Service crash mid-saga:**
- Orders row persists with intermediate status (e.g. RESERVING).
- A recovery worker scans unfinished orders at startup and every minute, and resumes them. Each step is idempotent.
- Reservations have 15-minute TTL; expired reservations are auto-released by a sweeper.

**Stripe webhook never arrives:**
- The same scan asks Stripe about every order in PAYING. An order nobody pays stays PAYING: that is a known bug ([B1](./11-code-health.md)).

### UC-07: Order confirmation and tracking (MVP-lite)
- Confirmation page shown after successful checkout.
- User can view past orders on `/account/orders` (Orders.ListOrders by user_id).
- Order detail page shows status and line items.
- No email is sent.

### UC-08: Operator observability workflow
- Operator gets an alert for a high saga failure rate (alerts are planned in Phase 4; until then, the dashboards show it).
- Opens Grafana dashboard, filters to affected service.
- Drills into traces by trace_id; sees the full distributed flow.
- Cross-references logs by trace_id.
- Identifies root cause (e.g. Stripe API latency spike).

This is the "observability is the only debugging tool" experience we're building for.

## Business rules (MVP)

- Prices are snapshotted into the Order at creation time. Catalog price changes after order creation do not affect the order.
- Stock reservations expire after 15 minutes if not committed or released.
- A customer can't change an order. An admin can cancel a CONFIRMED order, which refunds it in full and returns the stock (ADR-023).
- Currency is USD everywhere.
- Tax is a flat 8% added at checkout (hardcoded).
- Shipping is a flat $9.99 (hardcoded).
- Creating an order and reserving stock accept an `Idempotency-Key` header: the same key returns the same order or reservation. Restocking doesn't yet ([code health](./11-code-health.md)).

## State diagrams

### Order lifecycle

```mermaid
stateDiagram-v2
    [*] --> PENDING : CreateOrder
    PENDING --> RESERVING : saga start
    RESERVING --> PAYING : inventory reserved
    RESERVING --> FAILED : insufficient stock
    PAYING --> CONFIRMED : payment captured
    PAYING --> FAILED : payment declined
    CONFIRMED --> REFUNDING : admin cancels
    REFUNDING --> CANCELLED : refund succeeded
    REFUNDING --> CONFIRMED : refund failed
    CONFIRMED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]

    note right of PAYING
        Every minute, a scan asks Stripe
        about orders still here
    end note
```

### Reservation lifecycle (Inventory)

```mermaid
stateDiagram-v2
    [*] --> RESERVED : Reserve(order_id, items)
    RESERVED --> COMMITTED : OrderConfirmed consumed
    RESERVED --> RELEASED : OrderFailed consumed
    RESERVED --> EXPIRED : TTL sweeper (15 min)
    COMMITTED --> RETURNED : OrderCancelled consumed
    COMMITTED --> [*]
    RELEASED --> [*]
    EXPIRED --> [*]
    RETURNED --> [*]
```

## Settled domain questions

1. Guest checkout: no. Customers sign in to check out.
2. Overselling: never (optimistic locking on stock).
3. Order numbers: human-friendly, `GMR-2026-00042`.

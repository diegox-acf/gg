# Admin audit log — design

**Date:** 2026-12-28
**Status:** Approved. Backend implemented (ADR-024); admin UI not yet
**Phase:** 5 — admin console, Milestone 2 (the last item)
**Related:** ADR-006 (outbox), ADR-013 (compose only), ADR-022 (admin RBAC), ADR-023 (cancellation)

## Problem

Admins can change prices, delete products, add stock and refund orders, and almost none of it
is recorded. Only a cancellation keeps who did it and why, and that is erased if the refund
fails. "Who changed this price?" and "why did this refund fail?" have no answer in the console.

## Scope

**In scope:** a permanent record of every successful admin change, the outcome of each refund,
a page to browse it, and an order's history on its detail page.

**Out of scope:** rejected requests (403, 409, validation errors), page views, customer actions,
export, retention limits, and history from before this ships.

## Decision: each service keeps its own log

Catalog, Inventory and Orders each get an `audit_log` table and write to it **in the same
transaction as the change**. A change without a record, or a record without a change, is then
impossible. The admin app reads all three and merges them.

**Alternative: a central audit service fed by Kafka.** Closer to the project's first learning
goal, but it needs a new service and database, plus an outbox and Kafka producer in Catalog,
which has neither. The page would also lag behind the change. The tables here are a sound source
for that service if it is wanted later, so nothing is lost by starting with them.

## What is recorded

| Service | Action | Details |
|---|---|---|
| Catalog | `product.created` | the new values |
| Catalog | `product.updated` | only the changed fields, old and new; nothing is recorded if none changed |
| Catalog | `product.deleted` | the product as it was |
| Catalog | `image.uploaded`, `image.deleted` | product id, image key |
| Inventory | `stock.restocked` | quantity added, resulting `available` |
| Orders | `order.cancel_requested` | reason, refund amount, attempt number |
| Orders | `order.cancelled` | refund id (actor: `system`) |
| Orders | `order.refund_failed` | why (actor: `system`) |

`order.refund_failed` closes a known gap: today that reason is only in the logs.

## Table

```sql
CREATE TABLE audit_log (
    id           BIGSERIAL PRIMARY KEY,
    occurred_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    actor_id     VARCHAR(255) NOT NULL,              -- Keycloak user id, or 'system'
    actor_email  VARCHAR(255),                       -- as it was at the time
    action       VARCHAR(100) NOT NULL,
    entity_type  VARCHAR(50)  NOT NULL,              -- product | stock | order
    entity_id    BIGINT       NOT NULL,
    entity_label TEXT         NOT NULL,              -- readable after the entity is deleted
    details      JSONB        NOT NULL DEFAULT '{}',
    trace_id     VARCHAR(32)                         -- opens the request in Grafana
);
CREATE INDEX idx_audit_log_entity ON audit_log (entity_type, entity_id, id DESC);
```

No code path updates or deletes rows.

`entity_label` is the product name, the order number, or `Product <id>` for stock, because
Inventory doesn't know product names. The admin app replaces the last one with the real name.

## Who did it

The admin app already forwards `X-User-Id`. It will also forward `X-User-Email`, because a
Keycloak id means nothing to a reader. Both rest on the trust model of ADR-022.

Admin writes without an `X-User-Id` are rejected with 400. A record with no actor is worthless.

## Changes to existing behaviour

- **Catalog's image upload and delete currently need no admin role.** They sit outside the
  `RequireAdmin` group, so anyone who can reach the service can delete product images. They move
  inside it. Nothing in either app calls them.
- `UpdateProduct` reads the row with `FOR UPDATE` first, to compare old and new values.
- Every write in `CancellationService` takes the row lock that `confirmRefund` already uses, so
  two overlapping cancels leave one record. This also fixes a lost update found on the way: saving
  the refund id could overwrite a cancellation its webhook had just committed.

## Reading it

Each service gets `GET /admin/audit?before=<id>&limit=50&entity_type=&entity_id=`, admin only,
newest first. `entity_type` and `entity_id` go together. The response is
`{"entries": [...], "next_before": <id or null>}`.

The admin app asks all three for a page, merges by time, and keeps one cursor per service for
the next page. If a service is down, the page shows the others and says which one is missing.

## Admin UI

- **Audit Log** page (`/audit`, new sidebar entry): time, admin, action, item, and a one-line
  summary such as "Price $149.00 → $129.00". Filter by service.
- **History** on the order detail page: that order's cancellation attempts and outcomes.

## Testing

- Each write leaves exactly one record, and rolling back the change also removes the record
  (real Postgres).
- An update with no changes leaves none. A repeated cancel leaves none.
- A failed refund leaves `order.refund_failed` with the reason.
- 403 without the admin role, including the image endpoints; 400 without an actor.
- Merging: order and cursors across three sources, and one source down.
- Browser check of both screens, then one live change per service. No Stripe purchase is needed:
  the refund records are covered by tests.

## Delivery

1. **Backend:** Catalog, Inventory, Orders, and ADR-024.
2. **Admin UI:** the page, the order history, and the docs.

Two pull requests, each usable on its own.

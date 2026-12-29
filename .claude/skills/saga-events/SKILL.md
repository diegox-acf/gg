---
name: saga-events
description: Rules and steps for adding or changing a Kafka event, an event consumer, an order status or a step of the checkout or cancellation saga in gg-orders and gg-inventory. Use before planning or writing such a change.
---

# Changing events and saga steps

Read first: `gg-docs/03-architecture.md` (Kafka topics, outbox, saga), the CLAUDE.md of the service,
and ADR-018, ADR-019 and the payment ADRs named in `gg-orders/CLAUDE.md`.

## Answer these before writing code

Put the answers in the spec or plan:

1. **What if it arrives twice?** From Kafka, from Stripe, or from the recovery worker running at the
   same time.
2. **What if it arrives late, or after another event?** For example `OrderFailed` after the
   reservation expired. Only events with the same `aggregate_id` on the same topic keep their order.
3. **What if we crash right after this step?** Say who picks it up: the recovery worker, the sweeper,
   the outbox poller or a redelivery.
4. **What undoes it?** Every step that reserves or charges something needs a step that gives it back.
5. **What if the answer never comes?** A timeout means "unknown", not "failed".

## Publishing an event

- Write the outbox row in the same transaction as the change.
  - Orders: `outbox.save(new OutboxEvent(...))` inside the `@Transactional` method or transaction template.
  - Inventory: `writeOutbox` or `writeStockOutbox` in `internal/postgres/repository.go`, with the same `tx`.
- Store the `traceparent` with it, as the existing rows do, or the trace breaks at Kafka.
- `aggregate_id` is the Kafka key and decides the ordering. Inventory reads it as **the order id** on
  `orders.order-created`. On the `inventory.*` topics it is the reservation or product id, and the order
  id is in the payload.
- Prefer a new event type on an existing topic. A new topic must be added to `kafka-init` in
  `gg-local/docker-compose.yml`, which also creates its `.dlq`: topics are never created automatically.
- Change a payload only by adding fields. Old events may still be waiting in Kafka.

## Consuming an event

- Skip events already in `consumed_events`, and record the event only when its work is saved.
- Ignore event types you don't know. Don't send them to the dead-letter topic.
- Make the work itself safe to repeat too. In Inventory the work and the `consumed_events` row are
  separate transactions, so a crash between them runs the work again.
- Temporary errors (database down) are retried. Only a message that can never work goes to the
  dead-letter topic.
- Commit the Kafka offset after the database, never before.

## Changing an order's status

- Add the status to the `CHECK` constraint in a new migration, and look for every place that lists
  statuses: `idx_orders_status_created`, the recovery worker's query, the admin and store badges, and
  the Grafana dashboards.
- Each change is its own short transaction that locks the order with `findByIdForUpdate` and checks the
  current status again. No Stripe or Inventory call inside it.

## Tests to write first

- The change and its outbox row are saved together, or not at all.
- The same event twice has the effect of one.
- The event arrives after the order or reservation already ended.
- Two actors at the same time (webhook and recovery worker, two consumers): see
  `CheckoutConcurrencyTest` and `CancellationConcurrencyTest` in Orders.
- The trace continues: see `CheckoutTraceTest`.

## Before finishing

- Update the topic list in `03-architecture.md` and the event table in `09-data-model.md`.
- Write an ADR if the way services work together changed.
- Try it with the `live-check` skill, including one failure, such as stopping a service halfway.

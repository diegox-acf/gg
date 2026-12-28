# gg-orders

Java 21 / Spring Boot 3.5 service that owns orders and runs the checkout and cancellation sagas:
reserve stock over REST (ADR-018), take payment with Stripe, then publish the outcome to Kafka.
Boot 3.5 is deliberate. `user_id` and `product_id` have no foreign keys.

Before changing a saga, read its ADRs: 020, 021 and 027 (payment), 023 and 028 (refunds),
025 (tracing).

## Sagas and Stripe
- `SagaOrchestrator` handles checkout, `CancellationService` handles refunds, and
  `SagaRecoveryWorker` finishes whatever got stuck.
- **Stripe's webhook decides the outcome**, not the API response. After a timeout or 5xx the result
  is unknown, so leave the status alone and let the webhook or the worker settle it.
- Never call Stripe or Inventory inside a database transaction. Each status change is its own short
  transaction and locks the order row (`findByIdForUpdate`), because webhooks, admins and the worker
  can overlap.
- Webhooks arrive more than once and out of order. `payment_events` removes duplicates.
- Close a payment at Stripe before marking its order `FAILED`, or the customer can still be charged.

## Orders and money
- Prices come from Catalog, never from the client. Totals are stored once and not recalculated.
- Amounts are `long` cents in Java and `BIGINT` in the database.
- Creating an order is idempotent on `Idempotency-Key`.

## Events
Write the outbox row in the same transaction as the change; `outbox/` publishes it. Consumers skip
events they have seen (`consumed_events`) and send failures to a dead-letter topic after retries.

## Conventions
- Controllers stay thin; rules live in services.
- Migrations are `src/main/resources/db/migration/V{n}__description.sql` and run on startup.
- Tracing comes from the OpenTelemetry Java agent. Read trace ids through `common/Tracing`, because
  the MDC is empty in application code.
- Tests use Testcontainers, and a local fake HTTP server for Stripe. No mocked database.
- Formatting is Google Java Format: run `./gradlew spotlessApply`, or CI fails.

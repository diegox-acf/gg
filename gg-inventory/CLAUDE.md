# gg-inventory

Go service that owns stock and reservations for the checkout saga. `product_id` and `order_id` are
plain columns with no foreign key. Layout, SQL, error, config and test conventions are the same as
Catalog's: read `../gg-catalog/CLAUDE.md` too.

Orders calls it over REST to reserve. It commits, releases or returns stock when it consumes
`OrderConfirmed`, `OrderFailed` or `OrderCancelled` from Kafka (`internal/events/`).

## Two kinds of locking, on purpose
- **Stock is optimistic.** Change it only through `applyStockDelta`: read `version`, then update
  `WHERE version = $expected`, retrying up to `maxCASAttempts`. Never lock a stock row.
  Not enough stock returns `ErrInsufficientStock` without a retry.
- **A reservation's status change locks its row** (`SELECT … FOR UPDATE`). Without it, two
  overlapping cancellations returned the same stock twice.

## Transactions and idempotency
- Each operation is one transaction: stock, reservation row and outbox event together.
- Reserve is idempotent on the request's key; each row stores `<requestKey>:<product_id>`. An
  `Idempotency-Key` header overrides the one in the body.
- Commit, release and return do nothing if the reservation is already in the target state.

## Other
- Domain errors become HTTP statuses in `rest.writeDomainError`.
- `/admin/*` needs the `admin` role; writes also need `X-User-Id` and are audited (ADR-024).
- Stock is seeded over a wide range of product ids, because Inventory can't see the catalog's.

# gg-catalog

Read-heavy Go service that owns products, categories, product images and their audit log. Never
stock counts or orders. `gg-inventory` follows the same layout and conventions.

## Layering
`rest/` → `catalog/` ← `postgres/`, through the `catalog.Repository` interface.
- `catalog/` holds the plain structs, the interface and all business rules and validation. It
  imports neither `postgres/` nor `rest/`, and never sees `*http.Request`.
- `rest/` handlers parse input and call the service. Write responses only with `writeJSON` and
  `writeError`.
- `cmd/catalog/main.go` is wiring only.

## Database
- Raw SQL with pgx, no ORM. Queries are constants in `internal/postgres/queries.go`; the `Scan`
  order must match the `SELECT` order.
- Lists use keyset pagination on `id`, never `OFFSET`: fetch `PageSize+1` rows to know if there
  is a next page.
- Migrations are `migrations/NNNNNN_description.{up,down}.sql`, safe to rerun (`IF NOT EXISTS`,
  `ON CONFLICT DO NOTHING`).

## Admin writes
Product and image writes need the `admin` role and an `X-User-Id`, and record an audit entry in the
same transaction (ADR-022, ADR-024).

## Observability
HTTP middleware and `otelpgx` already create spans for every request and query. Don't add manual
spans for those. Trace ids reach the logs in `internal/rest/middleware.go`.

## Errors and config
- Wrap errors with context (`fmt.Errorf("…: %w", err)`). Either log an error or return it, not both.
- "Not found" is `pgx.ErrNoRows`, passed up unchanged; handlers turn it into a 404.
- Environment variables are read only in `internal/config`.

## Tests
Service rules are tested through `catalog.Service`; SQL is tested against a real Postgres with
Testcontainers, never a mocked driver. `testify/require` for what must stop the test, `assert` for
the rest.

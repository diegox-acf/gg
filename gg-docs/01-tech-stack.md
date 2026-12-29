# 01 — Tech Stack

What the project uses today. The reasons, and what was rejected, are in the
[decision log](./06-decision-log.md). Exact versions live in each service's `go.mod`,
`build.gradle.kts` or `package.json`, and in `gg-local/docker-compose.yml`.

## Services

| Service | Language | Framework | Why |
|---|---|---|---|
| Catalog | Go | Standard library + chi | Read-heavy, low memory, simple REST |
| Inventory | Go | Standard library + chi | Stock reservations need good concurrency and low latency |
| Orders | Java 21 | Spring Boot 3.5 | Transactions and the checkout saga; Spring's transaction support earns its complexity here |
| Storefront and admin | TypeScript | Next.js 16 (App Router), React 19 | Server rendering, and a backend-for-frontend so the browser never calls a service directly |

Payments live inside Orders. Splitting them out, and a Notifications service, are optional
[Phase 5 extensions](./05-roadmap.md).

### Catalog and Inventory (Go)

| Concern | Tool |
|---|---|
| HTTP | `go-chi/chi` |
| Database | `jackc/pgx`, raw SQL, no ORM |
| Migrations | `golang-migrate`, run with `make migrate-up` (part of `make up`), not at startup |
| Kafka (Inventory) | `twmb/franz-go` |
| Configuration | `caarlos0/env` |
| Logs | `log/slog`, with trace and span ids |
| Traces and metrics | OpenTelemetry: `otelhttp` and `otelpgx` |
| Tests | `testify` and `testcontainers-go`, against a real Postgres |
| Linting | `golangci-lint` v2 |
| Image | Multi-stage Docker build |

Patterns: repository interfaces in both. Inventory adds optimistic locking on stock, a
transactional outbox and an idempotent consumer.

### Orders (Java)

| Concern | Tool |
|---|---|
| REST calls | Spring `RestClient`, to Catalog and Inventory |
| Database | Spring Data JPA and Hibernate, HikariCP |
| Migrations | Flyway, at startup |
| Kafka | `spring-kafka` |
| Money | `long` cents (`BIGINT` in the database), never `BigDecimal` or `double` |
| Payments | `stripe-java`. The browser confirms the card, the webhook decides the outcome (ADR-020, ADR-021) |
| Logs | Logback with `logstash-logback-encoder` |
| Tracing | OpenTelemetry Java agent |
| Concurrency | Virtual threads |
| Tests | JUnit 5, Mockito, Testcontainers |
| Build and style | Gradle (Kotlin DSL), Spotless with Google Java Format |

Patterns: orchestrated saga (ADR-018), explicit order state machine, transactional outbox,
idempotent consumer.

### Storefront and admin (TypeScript)

| Concern | Tool |
|---|---|
| Workspace | pnpm and Turborepo |
| Styling | Tailwind CSS 4 |
| Components | Our own, in `@gg/ui`. shadcn/ui is approved but not installed |
| Reading data | Server Components |
| Changing data | Server Actions |
| Client state | React; Zustand for small UI state only |
| Login | Auth.js v5 with Keycloak (ADR-017) |
| Cart | Redis, through Server Actions |
| Card form | Stripe Elements |
| Tracing | `@vercel/otel` |
| Tests | Node's own test runner, on plain modules. There are no browser tests yet |
| Linting | ESLint |

| Package | What it is |
|---|---|
| `@gg/ui` | Shared components, `cn()` and the brand fonts |
| `@gg/auth` | Keycloak and Auth.js |
| `@gg/types` | Shared TypeScript types |

## Communication

| Pattern | Technology |
|---|---|
| Service to service, needs an answer | REST (JSON) |
| Browser to services | Through the Next.js apps |
| Events | Kafka, always through an outbox table (ADR-006, ADR-014) |
| Delivery | At least once, with consumers that skip duplicates (ADR-019) |

## Data stores

| Store | Used for |
|---|---|
| PostgreSQL 17 | One database each for Catalog, Orders and Inventory, plus Keycloak's own |
| Redis 7 | Carts |
| Local volume | Product images. The S3 option in Catalog is an empty placeholder: uploads to it fail |

A service never reads another service's tables. The only exception is Grafana's read-only role (ADR-026).

## Infrastructure

Everything runs from `gg-local/docker-compose.yml` (ADR-013). There is no deployment yet; moving to
AWS with Terragrunt and Terraform is a [later phase](./05-roadmap.md) and needs its own ADR.

| Concern | Tool |
|---|---|
| Events | Kafka 4 (KRaft), with Kafka UI |
| Identity | Keycloak 26 |
| Traces | OpenTelemetry Collector → Tempo |
| Metrics | OpenTelemetry Collector → Prometheus |
| Logs | OpenTelemetry Collector → Loki |
| Dashboards | Grafana |
| Alerts | None yet (Phase 4) |
| CI | GitHub Actions: lint, tests, build and Docker build for the services that changed |

Not in place yet: image scanning, automatic dependency updates, load tests (k6, Phase 4).

## Security

| Concern | Today |
|---|---|
| Customers and admins | Keycloak and Auth.js; an HTTP-only session cookie |
| Admin endpoints | The admin app sends the user's roles in a header, and each service checks for `admin` (ADR-022) |
| Service to service | No authentication. The services trust their network, so they must not be reachable from outside |
| Secrets | `gg-local/.env`, git-ignored. Database and Keycloak passwords are public development defaults |

The last two rows must change before any deployment.

## Naming

- Folders, images and release tags: `gg-{service}`. All of them live in this repository (ADR-015).
- npm packages: `@gg/{name}`.

## Versions

- Pin versions in lock files. Compose still has some `latest` images ([code health](./11-code-health.md)).
- A major upgrade gets its own pull request. If it can change behaviour, it gets a spec first.

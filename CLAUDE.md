# GG Gaming

Gaming hardware e-commerce (GPUs, CPUs, peripherals), built solo as a learning project to
production standards. Learning priorities, in order: service communication (events, saga),
observability, containers, frontend, payments, security.

Go (`gg-catalog`, `gg-inventory`), Java/Spring (`gg-orders`), Next.js (`gg-storefront`: store and
admin console), Postgres, Redis, Kafka, Stripe test mode, OpenTelemetry + Grafana.
Each service has its own `CLAUDE.md`, loaded when you work there.

## Read what the task needs
| Before you… | Read |
|---|---|
| make a design decision, or change how services talk | the matching ADR in `gg-docs/06-decision-log.md` (long: search its `## ADR-` headings) and `gg-docs/03-architecture.md` |
| touch a database schema | `gg-docs/09-data-model.md`, and update it with the change |
| add a feature | `gg-docs/05-roadmap.md` for status, `gg-docs/00-vision-and-scope.md` for non-goals |
| write any UI | the `gg-gaming-design` skill |
| test payments | `gg-docs/10-test-cards.md` |

## Rules that must not break
- Accepted ADRs are immutable. Push back on requests that contradict one; to change it, write a new
  ADR that supersedes it. Non-trivial decisions get an ADR.
- Private databases: services share data by REST or Kafka, never SQL or foreign keys. The one
  exception is Grafana's read-only role (ADR-026).
- Every event goes through the outbox, in the same transaction as the change it describes (ADR-006).
- Every mutating operation is idempotent.
- Money is integer cents, never floating point.
- Never edit a migration that is on `main`: add a new one. A hook enforces this for Edit and Write.
- Docker Compose is the only infrastructure (ADR-013).

## Commands
Run from the repo root in bash.

| Task | Command |
|---|---|
| First time only: create `gg-local/.env` | `make env` |
| Start the full stack, rebuilding | `make up` |
| Stop it and keep the data | `make down` |
| Check Catalog or Inventory | `cd gg-catalog && go build ./... && go test ./...` |
| Check Orders | `cd gg-orders && ./gradlew spotlessApply && ./gradlew check` |
| Check the frontend | `cd gg-storefront && pnpm lint && pnpm check-types && pnpm test && pnpm build` |

- `make infra-down` **deletes every database**. Don't use it to stop the stack.
- Go and Java tests need Docker running (Testcontainers).
- CI also runs `golangci-lint` v2 on the Go services.

## Before calling something done
- For a bug, write the failing test first and watch it fail.
- Run the checks above for every service you changed.
- For UI, look at the page in a browser. For payments, say whether it ran against real Stripe.
- Report what was not tested.

## Git
- Branch from `main` as `feat/…`, `fix/…`, `docs/…` or `chore/…`; one small pull request per change.
  Commits follow Conventional Commits, e.g. `fix(orders): …`.
- CI runs only for the services whose files changed.
- `gg-{service}/{version}` branches are only for releases: merging one tags `gg-{service}/v{version}`.
- The repository is public: no secrets, no personal data.

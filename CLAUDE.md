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
| add a feature | `gg-docs/12-sdd-workflow.md`, `gg-docs/05-roadmap.md` for what is next, `gg-docs/00-vision-and-scope.md` for non-goals |
| change an event, a consumer, an order status or a saga step | the `saga-events` skill |
| fix something in old code | `gg-docs/11-code-health.md`: it may already be listed |
| write any UI | the `gg-gaming-design` skill |
| test payments | `gg-docs/10-test-cards.md` |

`gg-docs/` is the source of truth. If a spec, a plan, a skill or this file disagrees with it, the doc wins.

## How features are built: spec-driven development
Steps, reviewers, effort levels and what to do when something changes halfway: `gg-docs/12-sdd-workflow.md`.
- `/speckit-specify` → `-clarify` → `-plan` → `-tasks` → `-analyze` → `-implement` → `-converge`, one
  feature at a time, on a branch `NNN-feature-name`. Files go in `specs/NNN-feature-name/`, never in `gg-docs/`.
- **Stop for Diego's approval** of the spec, of the plan, and of the finished feature.
- Bugs with a clear right behaviour, upgrades and docs don't need a spec. Anything that changes how the
  services work together does.
- Tests are required, although Spec Kit's templates call them optional.
- Spec Kit is pinned: `uvx --from specify-cli==1.5.1 specify …`. Don't use the global `specify` here.
- **ECC is for reviewers only.** Diego has approved running these without asking, in parallel, after each
  user story, for the files that changed: `ecc:go-reviewer`, `ecc:java-reviewer`,
  `ecc:typescript-reviewer`, `ecc:react-reviewer`, `ecc:database-reviewer`; and `ecc:security-reviewer`
  before finishing. They report only. Don't use ECC's planning flows (`plan`, `prp-*`, `orch-*`).

## Rules that must not break
- Accepted ADRs are immutable. Push back on requests that contradict one; to change it, write a new
  ADR that supersedes it. Non-trivial decisions get an ADR.
- Private databases: services share data by REST or Kafka, never SQL or foreign keys. The one
  exception is Grafana's read-only role (ADR-026).
- Every event goes through the outbox, in the same transaction as the change it describes (ADR-006).
- Every mutating operation is idempotent.
- Money is integer cents, never floating point.
- Never edit a migration that is on `main`: add a new one. A hook enforces this for Edit and Write.
- Docker Compose is the only infrastructure (ADR-013). `gg-infra/` is kept for the later AWS phase: leave it alone.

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
- For UI, look at the page in a browser. To try a change without touching the local databases, use the
  `live-check` skill. For payments, say whether it ran against real Stripe.
- Report what was not tested.

## Git
- Branch from `main` as `NNN-feature-name` (features with a spec), `fix/…`, `docs/…` or `chore/…`; one
  small pull request per change. Diego merges.
  Commits follow Conventional Commits, e.g. `fix(orders): …`.
- CI runs only for the services whose files changed.
- `gg-{service}/{version}` branches are only for releases: merging one tags `gg-{service}/v{version}`.
- The repository is public: no secrets, no personal data.

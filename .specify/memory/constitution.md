# GG Gaming Constitution

This file turns `gg-docs/` into rules that every spec, plan and task is checked against. `gg-docs/` is
the source of truth: the reasons and details live there and are linked from here.

## Core Principles

### I. Private Databases

- A service MUST NOT read or write another service's tables. Data is shared by REST or Kafka only.
- Ids from another service MUST be plain columns, without a foreign key.
- The only exception is Grafana's read-only role (ADR-026).

**Why:** shared tables tie services together until none of them can change alone.

### II. No Lost Events

- Every event MUST be written to the outbox in the same transaction as the change it describes
  (ADR-006).
- Every consumer MUST skip events it has already processed, and MUST NOT mark one as done before its
  work is saved (ADR-019).
- An event that can't be processed MUST end up where someone can see it and send it again.

**Why:** one lost event can leave a paid order without its stock, and nobody would notice.

### III. Safe to Repeat

- Every operation that changes data MUST be idempotent: doing it twice has the same result as once.
- Every plan MUST say what happens when a request, an event, a webhook or a click arrives twice, or
  in the wrong order.

**Why:** retries, redeliveries and double clicks are normal in a distributed system.

### IV. Every Checkout Ends

- Every saga step MUST have a defined result for success, failure, timeout and a crash halfway.
- An order MUST NOT stay unfinished forever, and stock MUST NOT be sold twice.
- A spec that touches the saga MUST list these cases and how each one is tested.
- A database transaction MUST NOT contain a call to another service or to Stripe.
- Every call to another system MUST have a timeout.

**Why:** the failures between the steps are the hard part of this project, and its main lesson.

### V. Money Is Exact

- Amounts MUST be integer cents, in every language and in the database.
- Prices MUST come from Catalog and never from the client. Totals are stored once.
- Stripe's webhook decides whether a payment or refund succeeded. An unknown answer MUST be treated as
  unknown, never as a failure (ADR-020).
- A payment MUST be closed at Stripe before its order fails (ADR-027).

**Why:** rounding errors and wrong guesses cost a real customer real money.

### VI. Visible in Production

- A request MUST stay one connected trace across services, Kafka and Stripe webhooks (ADR-025).
- Failures MUST be logged once, with the trace id, and MUST NOT be hidden behind a success message.
- A feature that adds a way to fail MUST say how the operator finds out: a dashboard, a log or an alert.
- Logs and traces MUST NOT contain personal data or secrets.

**Why:** observability is the second learning goal, and the only way to debug a saga.

### VII. Tests Are Required

- Every spec MUST have testable acceptance criteria, and every task list MUST include test tasks.
- Tests MUST be written before the code they cover. A bug fix MUST start with a test that fails because
  of the bug.
- SQL and Kafka code MUST be tested against real Postgres and Kafka in containers, never mocks.
- Every feature MUST be tried in a running stack. For payments, the result MUST say whether it ran
  against real Stripe.

**Why:** the unit tests all passed while the code had 17 important bugs.

### VIII. Safe by Default

- Admin endpoints MUST check the role in the service itself, and admin changes MUST be recorded in the
  audit log (ADR-022, ADR-024).
- Secrets, personal data and exploitable security findings MUST NOT be committed. The repository is
  public.
- Ports MUST only be open to this computer until the services authenticate each other.

**Why:** habits from a learning project are the ones that reach production.

### IX. Small Enough to Finish

- A feature MUST serve the learning goals in `gg-docs/00-vision-and-scope.md` and MUST NOT add one of
  its non-goals.
- Ideas outside the current spec MUST go to the roadmap, not into the code.
- New libraries, services and infrastructure MUST be justified in the plan against what is already
  here.

**Why:** one developer builds and maintains all of this.

## Technical Constraints

- **Infrastructure:** Docker Compose only, until a new ADR replaces ADR-013 for the AWS phase.
- **Stack:** the languages and tools in `gg-docs/01-tech-stack.md`. A new one needs an ADR.
- **Migrations:** one that is on `main` MUST NOT be edited. Add a new one, and update
  `gg-docs/09-data-model.md` with it.
- **Frontend:** pnpm only. The browser never calls a service directly, except for product images. UI
  follows the `gg-gaming-design` skill and works from 320 px to 1440 px.

## Development Workflow

- Features follow `gg-docs/12-sdd-workflow.md`, one at a time, each on its own branch.
- Diego MUST approve the spec, the plan and the finished feature before the next step starts, and
  Diego merges every pull request.
- When something changes halfway, the highest wrong file MUST be fixed first (docs → spec → plan → tasks
  → code). Code MUST NOT do something the spec contradicts.
- A feature is done only when `/speckit-converge` reports "Converged", the reviews are resolved, the
  checks in `CLAUDE.md` pass for every changed service, and what was not tested is reported.

## Governance

- **Order of authority:** `gg-docs/`, then this constitution, then specs, plans and tasks. If this file
  disagrees with a doc, the doc wins and this file MUST be corrected.
- **Changing it:** record the decision in a new ADR, update the affected doc, then update this file with
  `/speckit-constitution`. Diego approves every change.
- **Versions:** MAJOR when a principle is removed or its meaning changes, MINOR when a principle or
  section is added, PATCH for wording.
- **Checking:** every plan MUST pass its Constitution Check before and after design. `/speckit-analyze`
  and `/speckit-converge` treat a broken MUST as critical.
- **Existing code:** some of it breaks these rules today; `gg-docs/11-code-health.md` lists where. New
  work MUST NOT add to that list, and a feature that touches such code MUST fix it or say why not.
- **Exceptions:** a plan may break a rule only if it records why, which simpler option was rejected, and
  that Diego approved it.

**Version**: 1.0.0 | **Ratified**: 2026-12-28 | **Last Amended**: 2026-12-28

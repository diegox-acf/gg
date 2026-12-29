# 11 — Code health

State of the code on 2026-12-28 (commit `309d5e0`), before the project moved to spec-driven
development. It is a snapshot: fixes are tracked in their own pull requests, not here.

**How it was done:** every check in `CLAUDE.md`, dependency scans, and one review each for Go, Java,
server-side TypeScript, React, SQL and security. **Read** means the fault was found by reading the
code and checked a second time. **Reported** means one reviewer found it and it still needs a
failing test. Nothing here was reproduced in a running stack.

Security findings that could be exploited are not listed, because this repository is public.

## Checks

| Service | Result | Statement coverage by package |
|---|---|---|
| Catalog | Build, vet and tests pass | 19% rules, 56% SQL, 32% HTTP |
| Inventory | Build, vet and tests pass | 50% rules, 65% SQL, 42% HTTP, 57% events |
| Orders | `./gradlew check` passes, 127 tests | Not measured: no coverage tool |
| Storefront and admin | Lint, types, tests and build pass | 28 tests (4 store, 24 admin), none in a browser |

## Bugs

### High
| # | Where | Problem | Suggested fix | Basis |
|---|---|---|---|---|
| B1 | `SagaOrchestrator.reconcilePayment`, Inventory `CommitOrder` | A customer who pays more than 15 minutes after checkout gets a CONFIRMED order whose stock was already put back on sale. Abandoned orders also stay PAYING forever. `03-architecture.md` says the recovery scan prevents this; it doesn't for an unpaid order. | Close the payment at Stripe and fail the order before the reservation expires. Needs an ADR. | Read |
| B2 | `gg-inventory/internal/events/consumer.go` `handle` | After about 1.5 s of failed retries an event goes to the dead-letter topic, which nobody reads. If that publish fails too, the offset is committed anyway and the event is lost. A short database outage can lose a paid order's stock. | Commit only after success or a stored dead letter; wait longer for temporary errors. | Read |
| B3 | `gg-catalog/internal/postgres/repository.go:51` | Each page boundary skips one product: the token is the id of the extra row, and the next page starts after it. | Use the last returned row's id. | Read |
| B4 | `SagaRecoveryWorker` | The scan has no age limit, so it can pick up a checkout still in progress and fail a healthy order. The docs say "older than N seconds". | Only recover orders not updated for a while; treat "in progress" answers as unknown. | Read (no age limit); Reported (the failure) |
| B5 | `gg-inventory/internal/postgres/repository.go` `Reserve` | Stock rows are locked in cart order. Two carts with the same products in opposite order can deadlock, and one order fails. | Sort items by product id; retry the transaction. | Read (order); Reported (deadlock) |
| B6 | `RestClientConfig`, `OrderService.persist` | Calls to Catalog and Inventory have no timeout, and Catalog is called inside the order's database transaction. One slow service can stall Orders. | Set timeouts; fetch prices before the transaction. | Read |
| B7 | `components/cart/cart-provider.tsx:51` | After login the page keeps showing the guest cart, while the server has merged it with the saved one. The order can include items the customer didn't see. | Reset the provider when the user or the server's cart changes. | Read |
| B8 | `app/page.tsx`, `home-hero.tsx` | The main home page links go to `/category/gpus` and `/category/cpus`; the slugs are `gpu` and `cpu`, so they return 404. | Correct the links, from one shared source. | Read |
| B9 | `app/category/[slug]/page.tsx:37` | Category pages show only the first 20 products and drop the next-page token. | Paginate. | Read |
| B10 | `order-confirmation.tsx` | One failed status request ends the polling, and after 30 s it stops. The page then says "finalizing" forever. | Catch and retry; show a "still processing" message. | Read |
| B11 | `apps/admin/lib/actions/products.ts:35` | An empty price is saved as $0. | Reject an empty price. | Read |
| B12 | `gg-catalog/internal/catalog/service.go` `DeleteImage` | Seeded products share image files. Deleting one product's image breaks it for the others (one file is used 30 times). | Delete the file only when no row uses it. | Read |
| B13 | Both apps | No `error.tsx` or `not-found.tsx`. A failed cart or checkout action replaces the page or leaves it loading. | Add error pages; catch failed actions. | Read (missing files) |
| B14 | `nav.tsx`, `nav-client.tsx` | The mobile menu is positioned against the icon group, so it is only as wide as the icons. | Position it against the nav bar. | Read, not viewed |
| B15 | Store `globals.css`, `@gg/ui` button | In the light theme accent text has about 1.05:1 contrast, and keyboard focus is invisible on clipped buttons. | An accent color for text; a visible focus style. | Reported |
| B16 | `apps/storefront/lib/actions/checkout.ts` `placeOrder` | Every click creates a new idempotency key. If Orders is slow and the customer tries again, there are two orders and two reservations. Breaks a `CLAUDE.md` rule. | One key per checkout attempt, kept across retries. | Read |
| B17 | `instrumentation.ts` in both apps | In Docker the store's traces never join the backend's, so a checkout shows up as separate traces (ADR-025 wants one). `@vercel/otel` only sends the trace header to URLs listed in `propagateContextUrls`, and none are. | List the service URLs. | Seen on a running stack (store); admin read only |

### Medium
- **Stock reserved twice or not at all** (Inventory `Reserve`, Reported): two calls with the same key at once return a 500, and a replay returns success even if the reservation has expired.
- **Restock is not idempotent** (Read by the Go review): a retry after a timeout adds the stock twice. Breaks a `CLAUDE.md` rule.
- **Redis outage** (Read): the store's root layout loads the cart with no fallback, so every page fails, not only the cart.
- **Keycloak calls** (Read): no timeouts, so login and token refresh can hang.
- **Mock products** (Reported): when Catalog is down the store shows mock products that can be added to a real cart, and their ids may match different real products.
- **Cart updates** (Reported): read, change and write are separate steps, so two tabs or two logins at once can lose or double items.
- **Prices at review** (Reported): the cart shows the price from when the item was added, but the order uses today's.
- **Silent errors** (Reported): several storefront failures are not logged, and a Keycloak outage reads "Invalid email or password".
- **Unlocked order updates** (Reported): `transition` and saving the payment id write the whole row without a lock, so they can undo a newer status.
- **Refund attempts** (Reported): a late result from attempt 1 can be applied to attempt 2.
- **Outbox** (Reported): Inventory's Kafka publish has no deadline, and in both services one unpublishable row blocks every later event.
- **Currency** (Reported): admin accepts any currency, but Orders always charges the number as US cents.
- **Growing tables** (Reported): outbox, consumed events and Stripe payloads are never cleaned up. `idempotency_keys` is unused.
- **Lists** (Reported): admin orders and stock use `OFFSET`; a customer's order history has no limit.
- **Checkout** (Reported): the stepper stays clickable while paying, each pass creates another order, and a missing Stripe key leaves a dead Pay button.
- **Admin with a service down** (Reported): shows "No orders yet" or a 404 instead of "unavailable". Tables are cut off on narrow screens.
- **Accessibility** (Reported): the cart drawer doesn't hold focus, the shipping step is not a form, errors aren't announced, and muted text is about 2.6:1.
- **Leftover pages** (Reported): the public `/components` page can put fake products in a real cart, and the home page shows an invented sale.
- **Startup, shutdown and `/ready`** (Reported): Go services stay up if their port is taken, stop without a deadline, and always report ready.

## Tooling
- **`make up` fails on a fresh clone** (Read): it copies `gg-product-images/`, which `.gitignore` excludes.
- **No `.gitattributes`:** Go files are checked out with CRLF on Windows, so `golangci-lint` run locally from Linux reports formatting errors that CI doesn't.
- **Seven `:latest` images** in Compose, and the Java agent in the Orders image is not pinned.
- **No restart policy** in Compose, although `03-architecture.md` relies on one.
- **Builds:** Next.js reports `middleware` as deprecated (use `proxy`), and the store's build tries to reach Redis because the client connects on import.
- `release-tag.yml` uses an older checkout action than the other workflows.

## Dependencies

| Part | State | Risk of upgrading |
|---|---|---|
| Go 1.25 | Support ended 2026-08-19 | Low: 1.27 |
| Go libraries | `govulncheck` reports 48 (Catalog) and 44 (Inventory) known vulnerabilities in reach. About 33 come from the local Go 1.26.2; most of the rest are in OpenTelemetry, `x/net`, chi and grpc | Low, except the OpenTelemetry log API (0.20 to 1.x) |
| Spring Boot 3.5.14 | Support ended 2026-06-30. Many known vulnerabilities in Tomcat, Spring and Jackson | Low to 3.5.16; high to 4.x |
| Next.js 16.2.6 | 14 critical entries in `pnpm audit`, most in Next.js and Auth.js | Low: 16.5.3 and the next Auth.js beta |
| pnpm 9.0.0 | Support ended 2026-04-30 | Low to medium |
| Keycloak 26.1 | Seven minor versions behind | Medium: check the realm import |
| ESLint 9 | One major version behind | Blocked: `eslint-plugin-react` doesn't support 10 yet |
| Stripe browser packages | One and two major versions behind | Medium: both move together, then a real test-mode checkout |
| Postgres 17, Redis 7, Node 22, Java 21 | Not urgent | — |

A scanner match is not proof that the code is affected: many apply to features this project doesn't use.

**Spring Boot 4** changes Jackson's packages, splits the starters and moves Testcontainers to 2.x (from
the reviewer's memory, to check against the migration guide). It needs its own spec.

## Docs that are wrong
- **00:** the admin console is still a non-goal.
- **01:** lists tools that are not used (shadcn/ui, TanStack Query, React Hook Form, Zod, Vitest, Playwright, Trivy, Dependabot, a `Money` type, an in-memory cache), says Next.js 15, PostgreSQL 16 and Kafka 3.7, and describes AWS security.
- **02:** says a confirmed order can't be cancelled, and the order diagram has no REFUNDING or CANCELLED. The signed-in cart lasts 30 days here and 90 in the roadmap.
- **03:** describes signed S3 uploads, circuit breakers, Prometheus scraping the services, payment events and a sweeper for PENDING orders that don't exist; gives Orders the wrong port (8081, it is 8083); and says a declined payment is failed by the recovery scan.
- **04:** written for Kubernetes, RDS and CloudFront, against ADR-013. Rate limits and circuit breakers don't exist.
- **06, ADR-021:** says an abandoned order "ages out"; nothing does that (see B1).
- **09:** `product_images`, `consumed_events`, `order_number_seq` and the outbox `traceparent` are missing, one statement is not valid SQL, and it describes events that nothing sends or reads.
- **README:** last updated 2026-05-09.

## Behaviour with no test
Paying after the reservation expires, recovery during a live checkout, a database or Kafka outage in the
consumer, opposite-order reservations, Catalog paging and images, HTTP timeouts, and everything in a
browser. Most valuable browser tests:
1. Guest cart, then login with a saved cart, then checkout.
2. A successful payment, and one where Orders is down while the page waits.
3. A declined card, then a second card.
4. Home to category to product on a phone, by keyboard, in both themes.
5. Admin: edit a product, restock, cancel and refund.

## Dead code
- Catalog: the S3 image store, `GetProductsByIDs`, the unused user and role helpers, two duplicate indexes.
- Inventory: the REST commit and release routes (Kafka does this).
- Orders: the `idempotency_keys` table, `RecoveryProperties`, `isTerminal`.
- Storefront: `NAV_ITEMS`, `toggleCart`, `clearLastOrder`, unused mock helpers, the `/components` page, the empty `@gg/types` package.

## `gg-infra/` for AWS later
Terraform modules exist for the network, EKS, ECR, RDS, secrets and GitHub access. The network, ECR, RDS,
secrets and GitHub modules look reusable. The SNS/SQS module is obsolete (ADR-014), EKS 1.30 and the Helm
charts are old, and nothing was validated. Choosing how to run the containers needs a new ADR.

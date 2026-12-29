# 04 — Scalability and Non-Functional Requirements

This is a learning project, so the numbers below are **targets for load tests**, chosen to put the
design under stress. None has been measured yet: that is the k6 feature of
[Phase 4](./05-roadmap.md). Everything runs in Docker Compose on one computer (ADR-013). Scaling out,
high availability and cloud costs belong to the later AWS phase.

## Load targets

| Metric | Target | Notes |
|---|---|---|
| Steady requests | 100 per second | Browsing and API traffic |
| Peak requests | 500 per second for 5 minutes | Simulated flash sale |
| Shoppers at once | 1,000 | Browsing and checking out |
| Checkouts | 50 per minute, 200 at peak | Where the saga is exercised |
| Catalog size | 500 products | About 350 are seeded |

One computer runs the load generator and the whole stack, so the first load test may show that these
need adjusting. Change them here, with the reason.

## Latency targets (95th percentile)

| Operation | Target |
|---|---|
| Product list page | 400 ms |
| Product page | 300 ms |
| Add to cart | 150 ms |
| Create an order | 2 s |
| Full checkout, including Stripe | 5 s |
| A trace shows up in Grafana | 30 s |

## Where state lives

| Store | Holds | If it is lost |
|---|---|---|
| Postgres | Orders, stock, products | Data loss |
| Redis | Carts | Customers lose their carts. It has no volume, so this happens when its container is recreated |
| Kafka | Events on their way | Unpublished events are still in the outbox; published but unread ones are lost |
| Docker volume | Product images | Copied again by `make up` |

The services keep no state of their own, so more than one copy could run. The outbox pollers already
allow it (`FOR UPDATE SKIP LOCKED`).

## Handling failures

| Concern | Today | Missing |
|---|---|---|
| A crash during checkout | A recovery scan resumes unfinished orders every minute | Expiry of unpaid orders |
| Oversold stock | Optimistic locking on each stock row | — |
| Duplicate events | Consumers skip event ids they have seen | — |
| Events that can't be processed | Retried, then sent to a dead-letter topic | Nobody watches those topics |
| Slow services | The Next.js apps stop waiting for a service after a few seconds | Timeouts on calls from Orders to Catalog and Inventory, and to Keycloak |
| Catalog is down | The store shows sample products | A clear "unavailable" message |
| Rate limiting, circuit breakers | None | Decide in a spec if load tests show the need |

The missing parts are in [code health](./11-code-health.md) and planned in the [roadmap](./05-roadmap.md).

## Requirements

| Category | Requirement |
|---|---|
| **Correctness** | No overselling, no double charges, no order stuck without an outcome |
| **Durability** | Every event is written to the outbox with the change it describes |
| **Observability** | All requests are traced; logs carry the trace id; request rate, errors and latency for every service |
| **Maintainability** | Clear service boundaries; an ADR for every important decision |
| **Developer experience** | The full stack starts with `make up` |

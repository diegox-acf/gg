# Test Cards

Stripe test cards for trying checkout and refunds locally, and what this app does with each one.
They only work with test keys (`sk_test_` / `pk_test_`), and no real money moves.

**For every card:** any future expiry (`12/34`), any 3-digit CVC (`123`), any postal code (`12345`).

Card numbers and Stripe's behaviour come from <https://docs.stripe.com/testing>. What the app does
was read from the code. Only the rows marked ✅ have also been run against real Stripe test mode.

## Start here

| I want to test… | Card |
|---|---|
| A normal purchase | `4242 4242 4242 4242` |
| A declined card | `4000 0000 0000 0002` |
| A bank confirmation step (3D Secure) | `4000 0025 0000 3155` |
| A refund that takes a while | `4000 0000 0000 7726` |

## Before you start: webhooks

Stripe reports results through webhooks, so something has to forward them to your machine:

```bash
stripe listen --all-snapshot --forward-to localhost:8083/webhooks/stripe
```

Or, without installing the Stripe CLI, from the repo root:

```bash
docker run --rm -it \
  -e STRIPE_API_KEY="$(grep '^STRIPE_API_KEY=' gg-local/.env | cut -d= -f2- | tr -d '\r')" \
  stripe/stripe-cli listen --all-snapshot \
  --forward-to host.docker.internal:8083/webhooks/stripe
```

It prints a `whsec_…` secret. If it differs from `STRIPE_WEBHOOK_SECRET` in `gg-local/.env`, copy it
there and run `docker compose up -d orders` in `gg-local/`, or Orders will reject every webhook.

**Without forwarding**, the recovery worker still asks Stripe once a minute, so a successful payment
is confirmed a little late. A decline is never noticed: the order stays `PAYING`.

## Successful payments

| Card | What Stripe does | Order ends as |
|---|---|---|
| `4242 4242 4242 4242` | Visa, succeeds | `CONFIRMED` ✅ |
| `4000 0025 0000 3155` | Asks for 3D Secure; choose to approve it | `CONFIRMED` |
| `4000 0000 0000 3220` | Always asks for 3D Secure 2; approve it | `CONFIRMED` |

While the 3D Secure window is open, the order stays `PAYING`. Rejecting it counts as a decline.

## Declined payments

The order ends as `FAILED`, Inventory releases the stock, and the Store dashboard counts it under
"Why checkouts failed".

| Card | Decline | Reason saved in `OrderFailed` |
|---|---|---|
| `4000 0000 0000 0002` | Generic decline | `payment_failed:card_declined` ✅ |
| `4000 0000 0000 9995` | Insufficient funds | `payment_failed:card_declined` |
| `4000 0000 0000 9987` | Lost card | `payment_failed:card_declined` |
| `4000 0000 0000 0069` | Expired card | `payment_failed:expired_card` |
| `4000 0000 0000 0127` | Incorrect CVC | `payment_failed:incorrect_cvc` |
| `4000 0000 0000 0119` | Processing error | `payment_failed:processing_error` |

The first three look the same because only Stripe's error code is saved, not its more detailed
decline code.

## Refunds

Buy with one of these cards, then use **Cancel & Refund** on the order in the admin console.

| Card | What Stripe does | What to expect |
|---|---|---|
| `4242 4242 4242 4242` | Refund succeeds straight away | `CANCELLED` within seconds, stock returned ✅ |
| `4000 0000 0000 7726` | Refund starts pending, succeeds later | `REFUNDING`, then `CANCELLED` |
| `4000 0000 0000 5126` | Refund succeeds, then fails minutes later | `CANCELLED`, and it stays that way (see below) |

## Other cases

- **Abandoned checkout:** reach the payment step and close the tab. The stock is released after 15
  minutes; the order stays `PAYING` and shows under "Unfinished checkouts" on the Store dashboard.
- **Refund refused outright:** no test card does this on demand. The Orders tests cover it.

## Known gaps

Found by reading the code while writing this page. Neither has been reproduced yet.

1. **Paying again after a decline can charge for a failed order.** The decline marks the order
   `FAILED` and releases its stock, but the payment form stays open and Stripe still accepts another
   card. If the second one works, Stripe takes the money and Orders ignores the confirmation
   (`SagaOrchestrator.finishConfirmed`). To retry safely, start a new checkout.
2. **A refund that fails after succeeding goes unnoticed.** The order is already `CANCELLED`, so
   `CancellationService.failRefund` ignores the failure. The customer has no refund, and neither the
   order nor the audit log says so.

---
name: stripe-test
description: Test checkout, declines or refunds on the local stack against real Stripe test mode, with webhooks forwarded.
disable-model-invocation: true
---

Test this against Stripe test mode: $ARGUMENTS

If that is empty, ask which card scenario from `gg-docs/10-test-cards.md` to run. Each run creates
real orders in the local store and test payments in the user's Stripe account, so run only what was
asked for.

1. **Stack:** `make up` if it isn't running. Wait for `http://localhost:8083/actuator/health`.
2. **Webhook secret:** the one in `gg-local/.env` may not match the API key, and then Orders rejects
   every webhook. Override it for this test, without printing it or editing `.env`:
   ```bash
   SECRET=$(docker run --rm --env-file gg-local/.env stripe/stripe-cli listen --print-secret | tr -d '\r\n')
   (cd gg-local && STRIPE_WEBHOOK_SECRET="$SECRET" docker compose up -d --no-deps orders)
   ```
3. **Forward webhooks:**
   ```bash
   docker run -d --name gg-stripe-listen --env-file gg-local/.env stripe/stripe-cli \
     listen --all-snapshot --forward-to host.docker.internal:8083/webhooks/stripe
   ```
4. **Run the scenario** in the browser. First check that the account's cart is empty, so nobody's
   items get bought. Demo accounts are in `gg-local/keycloak/realm-export.json`.
5. **Check all three places:** the order's status, the payment or refund at Stripe, and the stock
   and reservation in Inventory. The `5126` card's refund takes about two minutes to fail.
6. **Clean up:** `docker rm -f gg-stripe-listen`, then `docker compose up -d orders` in `gg-local/`
   to go back to the secret in `.env`. Cancel any payment you left unfinished.

Report the order numbers you created and anything that didn't match the test cards page.

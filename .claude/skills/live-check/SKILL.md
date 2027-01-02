---
name: live-check
description: Try a change in a throwaway copy of the full stack, without touching the user's own databases. Use to check a finished feature or fix in the browser, in the traces, or with a service stopped halfway.
---

# Live check in a throwaway stack

It runs the code of one or more branches as a separate Compose project (`ggcheck`) with its own empty
databases. For a payment against real Stripe, use the `stripe-test` skill instead.

## 1. Prepare

- It uses the normal ports, so the user's own stack must be down: `docker compose ls`. If it is up, ask
  before running `make down` (it keeps the data). Never run `make infra-down`.
- Leave containers of other projects alone.
- Work in a scratch folder outside the repository, called `$TMP_DIR` below. Never use or read
  `gg-local/.env`.

```bash
git worktree add --detach "$TMP_DIR/wt" <branch>      # merge other branches inside it if needed
cat > "$TMP_DIR/check.env" <<ENV
AUTH_SECRET=$(openssl rand -base64 32)
STRIPE_API_KEY=sk_test_fake
STRIPE_WEBHOOK_SECRET=whsec_fake
NEXT_PUBLIC_STRIPE_PUBLISHABLE_KEY=pk_test_fake
ENV
```

## 2. Start

The first build takes several minutes, so run it in the background and write the output to a file.

```bash
cd "$TMP_DIR/wt/gg-local"
docker compose -p ggcheck --env-file "$TMP_DIR/check.env" up -d --build \
  storefront admin inventory otel-collector tempo kafka-init
cd .. && make -C gg-catalog migrate-up && make -C gg-inventory migrate-up
```

- Add `prometheus` and `grafana` when checking metrics, dashboards or alerts.
- Product images: copy `gg-product-images/*` from the repository to `gg-local/volumes/images/` in the
  worktree. Only needed when looking at pages.
- Keep the fake Stripe key from reaching Stripe:
  `docker exec -u root ggcheck-orders-1 sh -c 'echo "127.0.0.1 api.stripe.com" >> /etc/hosts'`.
  Checkouts then stop before the card form.

## 3. Check

- **Browser:** store on port 3000, admin on 3002. Demo accounts are in
  `gg-local/keycloak/realm-export.json`.
- **Failures:** `docker compose -p ggcheck stop <service>` for an outage, `docker pause ggcheck-<service>-1`
  for a service that hangs, `docker kill` for a crash. Start it again and check that everything ends
  correctly.
- **Data:** `docker exec ggcheck-postgres-orders-1 psql -U postgres gg_orders -c "…"`, and the same for
  `inventory` and `catalog`.
- **Traces:** wait about 10 seconds, then ask Tempo which requests crossed two services. Always give
  `curl` a time limit.
  ```bash
  curl -s -m 12 -G localhost:3200/api/search --data-urlencode limit=5 --data-urlencode \
    'q={resource.service.name="gg-storefront-bff"} && {resource.service.name="gg-orders"}'
  ```
  Service names: `gg-storefront-bff`, `gg-admin-bff`, `gg-catalog`, `gg-orders`, `gg-inventory`.

## 4. Remove it

`-v` is safe here only because `-p ggcheck` names the throwaway project. Never leave `-p` out.

```bash
cd "$TMP_DIR/wt/gg-local"
docker compose -p ggcheck --env-file "$TMP_DIR/check.env" down -v --rmi local
cd <repository> && git worktree remove --force "$TMP_DIR/wt"
```

Report what was checked, what was not, and that payments did not run against real Stripe.

# gg-storefront

pnpm + Turborepo workspace with two Next.js 16 apps, each with its own backend-for-frontend.

- `apps/storefront` — the store, port 3000
- `apps/admin` — the admin console, `admin` role only, port 3002 (ADR-022)
- `packages/ui` (`@gg/ui`) — shared components, `cn()` and the brand fonts
- `packages/auth` (`@gg/auth`) — Keycloak + Auth.js

Use pnpm, never npm or npx. `pnpm dev --filter=storefront` runs one app.

## Data
- Server Components by default; `"use client"` only for state, events or browser APIs.
- Fetch in Server Components, change data in Server Actions (`lib/actions/`). The browser never
  calls a backend service directly.
- The cart lives in Redis (`lib/cart/`); `components/cart/cart-provider.tsx` mirrors it for instant
  updates. Zustand only holds small UI state, read through selectors.
- Admin screens handle a service being down: say what is missing and show the rest.

## UI
- Use the `gg-gaming-design` skill first. The real tokens are in each app's `app/globals.css`; when
  a doc disagrees with it, the CSS wins.
- Reuse `@gg/ui`. Its components are hand-built; shadcn/ui is approved but not installed.
- Colors come from Tailwind token classes (`text-danger`, `bg-surface`), not inline styles.
  Angled corners come from the `clip-cyber*` classes, not rounded ones.
- Mobile first, 320px to 1440px. Check new pages at 375, 768 and 1280.
- Every list needs an empty state with a way forward.
- No `window.confirm`: confirm inside the page.

## Patterns
Server Component for data with a Client Component for display; a custom hook for logic used twice;
compound components for multi-part UI (`Stepper`); optimistic updates where waiting feels slow.
Name the pattern in a one-line comment where you use it. No higher-order components or render props.

## Tests
`pnpm test` runs `*.test.ts` with Node's own test runner, so keep tested logic in plain modules with
no React or Next.js imports, and import them with the `.ts` extension.

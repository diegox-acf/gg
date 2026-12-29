// OpenTelemetry registration for the admin BFF. Next.js runs `register` once before
// any request, turning on automatic spans for requests, rendering, and server-side
// `fetch` — so admin → backend service calls join the same Tempo traces.
import { registerOTel } from "@vercel/otel";

export function register() {
  registerOTel({
    serviceName: process.env.OTEL_SERVICE_NAME ?? "gg-admin-bff",
    // The trace header only goes to the URLs listed here. Without them, each service starts its
    // own trace.
    instrumentationConfig: {
      fetch: {
        propagateContextUrls: [
          process.env.CATALOG_API_URL ?? "http://localhost:8080",
          process.env.INVENTORY_API_URL ?? "http://localhost:8082",
          process.env.ORDERS_API_URL ?? "http://localhost:8083",
        ],
      },
    },
  });
}

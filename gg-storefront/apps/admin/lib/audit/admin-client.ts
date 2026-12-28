import "server-only";

import { adminHeaders } from "@/lib/api/admin-headers";
import { fetchAllProducts } from "@/lib/catalog/client";
import {
  AUDIT_SOURCES,
  mergeAuditPages,
  type AuditCursors,
  type AuditPage,
  type AuditSource,
  type MergedAudit,
  type SourcedEntry,
} from "./log";

// Server-side client for the three audit logs (ADR-024). Import only from Server Components.

const BASE_URLS: Record<AuditSource, string> = {
  catalog: process.env.CATALOG_API_URL ?? "http://localhost:8080",
  inventory: process.env.INVENTORY_API_URL ?? "http://localhost:8082",
  orders: process.env.ORDERS_API_URL ?? "http://localhost:8083",
};
const TIMEOUT_MS = 4000;
const PAGE_SIZE = 50;
const MAX_PAGE_SIZE = 100; // the services cap it here

async function fetchPage(source: AuditSource, params: Record<string, string>): Promise<AuditPage> {
  const res = await fetch(`${BASE_URLS[source]}/admin/audit?${new URLSearchParams(params)}`, {
    signal: AbortSignal.timeout(TIMEOUT_MS),
    cache: "no-store",
    headers: { Accept: "application/json", ...(await adminHeaders()) },
  });
  if (!res.ok) throw new Error(`${source} GET /admin/audit → ${res.status}`);
  return (await res.json()) as AuditPage;
}

// Inventory only knows product ids, so its entries are labelled "Product 12". Swap in the real
// name; the label stays when the product is gone or Catalog can't be reached.
async function withProductNames(entries: SourcedEntry[]): Promise<SourcedEntry[]> {
  if (!entries.some((e) => e.entity_type === "stock")) return entries;
  const products = await fetchAllProducts().catch(() => []);
  const names = new Map(products.map((p) => [p.id, p.name]));
  return entries.map((e) =>
    e.entity_type === "stock"
      ? { ...e, entity_label: names.get(e.entity_id) ?? e.entity_label }
      : e,
  );
}

/** One page of the merged log. `missing` lists the services that couldn't be read. */
export async function fetchAuditLog(
  cursors: AuditCursors,
  only?: AuditSource,
): Promise<MergedAudit & { missing: AuditSource[] }> {
  const sources = (only ? [only] : AUDIT_SOURCES).filter((s) => cursors[s] !== "end");
  const results = await Promise.allSettled(
    sources.map((source) => {
      const before = cursors[source];
      return fetchPage(source, {
        limit: String(PAGE_SIZE),
        ...(before ? { before: String(before) } : {}),
      });
    }),
  );

  const pages: Partial<Record<AuditSource, AuditPage>> = {};
  const missing: AuditSource[] = [];
  results.forEach((result, i) => {
    const source = sources[i]!;
    if (result.status === "fulfilled") pages[source] = result.value;
    else missing.push(source);
  });

  const merged = mergeAuditPages(pages, cursors, PAGE_SIZE);
  return { ...merged, entries: await withProductNames(merged.entries), missing };
}

/** An order's own history, newest first. */
export async function fetchOrderHistory(orderId: number): Promise<SourcedEntry[]> {
  const page = await fetchPage("orders", {
    entity_type: "order",
    entity_id: String(orderId),
    limit: String(MAX_PAGE_SIZE),
  });
  return page.entries.map((e) => ({ ...e, source: "orders" }));
}

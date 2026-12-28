import Link from "next/link";
import { cn } from "@gg/ui";
import { fetchAllStock } from "@/lib/inventory/admin-client";
import { fetchAllProducts } from "@/lib/catalog/client";
import { Pagination } from "@/components/admin/pagination";
import { RestockControl } from "@/components/admin/restock-control";

const PAGE_SIZE = 25;
const THRESHOLD = 5;

// Product-driven inventory view. Inventory only knows product_id, so the BFF joins
// the real catalog products (which have names/SKUs) with their stock levels from the
// inventory service. Phantom stock rows (seeded ids with no product) are excluded.
export default async function InventoryPage({
  searchParams,
}: {
  searchParams: Promise<{ low_stock?: string; page?: string }>;
}) {
  const sp = await searchParams;
  const lowStock = sp.low_stock === "true";
  const page = Math.max(parseInt(sp.page ?? "0", 10) || 0, 0);

  const [productsR, stockR] = await Promise.allSettled([
    fetchAllProducts(),
    fetchAllStock(),
  ]);

  // Products are required (names); stock degrades to "—" if inventory is unreachable.
  if (productsR.status !== "fulfilled") {
    return (
      <div>
        <h1 className="font-display text-[22px] font-extrabold uppercase tracking-[0.06em] text-fg-1">
          Inventory
        </h1>
        <p className="mt-6 border border-danger/40 bg-danger/10 px-4 py-3 font-body text-[13px] text-danger">
          Couldn&apos;t load products — the Catalog service may be unreachable.
        </p>
      </div>
    );
  }

  const stock = stockR.status === "fulfilled" ? stockR.value : new Map();

  let rows = productsR.value.map((p) => {
    const s = stock.get(p.id);
    return {
      id: p.id,
      name: p.name,
      sku: p.sku,
      available: s ? s.available : null,
      reserved: s ? s.reserved : null,
    };
  });
  if (lowStock) {
    rows = rows.filter((r) => r.available != null && r.available <= THRESHOLD);
  }
  rows.sort((a, b) => a.name.localeCompare(b.name));

  const total = rows.length;
  const totalPages = Math.max(Math.ceil(total / PAGE_SIZE), 1);
  const pageRows = rows.slice(page * PAGE_SIZE, page * PAGE_SIZE + PAGE_SIZE);

  const toggleCls = (on: boolean) =>
    cn(
      "px-3 py-[6px] font-display text-[10px] font-semibold uppercase tracking-[0.1em] border transition-colors clip-cyber-xs",
      on
        ? "border-primary bg-primary/10 text-primary"
        : "border-border text-fg-3 hover:border-border-strong hover:text-fg-1",
    );

  return (
    <div>
      <h1 className="font-display text-[22px] font-extrabold uppercase tracking-[0.06em] text-fg-1">
        Inventory
      </h1>

      <div className="mt-5 flex gap-2">
        <Link href="/inventory" className={toggleCls(!lowStock)}>
          All products
        </Link>
        <Link href="/inventory?low_stock=true" className={toggleCls(lowStock)}>
          Low stock (≤ {THRESHOLD})
        </Link>
      </div>

      <p className="mt-4 font-body text-[12px] text-fg-3">
        {total} product{total === 1 ? "" : "s"}
        {stockR.status !== "fulfilled" && " · stock unavailable"}
      </p>
      <div className="mt-2 overflow-hidden border border-border bg-surface clip-cyber">
        <table className="w-full text-left">
          <thead>
            <tr className="border-b border-border font-display text-[10px] uppercase tracking-[0.1em] text-fg-3">
              <th className="px-4 py-3 font-semibold">Product</th>
              <th className="px-4 py-3 font-semibold">SKU</th>
              <th className="px-4 py-3 text-right font-semibold">Available</th>
              <th className="px-4 py-3 text-right font-semibold">Reserved</th>
              <th className="px-4 py-3 text-right font-semibold">Restock</th>
            </tr>
          </thead>
          <tbody className="font-body text-[13px] text-fg-1">
            {pageRows.length === 0 ? (
              <tr>
                <td colSpan={5} className="px-4 py-8 text-center text-fg-3">
                  No products match this filter.
                </td>
              </tr>
            ) : (
              pageRows.map((r) => {
                const low = r.available != null && r.available <= THRESHOLD;
                return (
                  <tr
                    key={r.id}
                    className="border-b border-border/50 last:border-0 hover:bg-elevated"
                  >
                    <td className="max-w-[280px] truncate px-4 py-3" title={r.name}>
                      {r.name}
                    </td>
                    <td className="px-4 py-3 font-mono text-fg-2">{r.sku}</td>
                    <td
                      className={cn(
                        "px-4 py-3 text-right font-mono",
                        low ? "text-warning" : "text-fg-1",
                      )}
                    >
                      {r.available ?? "—"}
                    </td>
                    <td className="px-4 py-3 text-right font-mono text-fg-2">
                      {r.reserved ?? "—"}
                    </td>
                    <td className="px-4 py-3">
                      <RestockControl productId={r.id} />
                    </td>
                  </tr>
                );
              })
            )}
          </tbody>
        </table>
      </div>
      <Pagination
        basePath="/inventory"
        params={{ low_stock: lowStock ? "true" : undefined }}
        page={page}
        totalPages={totalPages}
      />
    </div>
  );
}

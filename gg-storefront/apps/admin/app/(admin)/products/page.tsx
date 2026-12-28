import Link from "next/link";
import { Plus, Pencil } from "lucide-react";
import { fetchAllProducts, type CatalogProduct } from "@/lib/catalog/client";
import { formatCents } from "@/lib/format";
import { Pagination } from "@/components/admin/pagination";
import { StockStatusBadge } from "@/components/admin/stock-status-badge";
import { DeleteProductButton } from "@/components/admin/delete-product-button";

// The catalog list API paginates by opaque token rather than page number (and caps
// page_size at 100), so the BFF walks every page and pages the joined result itself.
const PAGE_SIZE = 25;

export default async function ProductsPage({
  searchParams,
}: {
  searchParams: Promise<{ page?: string }>;
}) {
  const sp = await searchParams;
  const page = Math.max(parseInt(sp.page ?? "0", 10) || 0, 0);

  let all: CatalogProduct[] = [];
  let error = false;
  try {
    all = await fetchAllProducts();
  } catch {
    error = true;
  }

  const totalPages = Math.max(Math.ceil(all.length / PAGE_SIZE), 1);
  const products = all.slice(page * PAGE_SIZE, page * PAGE_SIZE + PAGE_SIZE);

  return (
    <div>
      <div className="flex items-center justify-between">
        <h1 className="font-display text-[22px] font-extrabold uppercase tracking-[0.06em] text-fg-1">
          Products
        </h1>
        <Link
          href="/products/new"
          className="inline-flex items-center gap-2 border border-primary bg-primary/10 px-4 py-2 font-display text-[11px] font-semibold uppercase tracking-[0.1em] text-primary transition-colors hover:bg-primary/20 clip-cyber-btn"
        >
          <Plus className="size-4" /> New product
        </Link>
      </div>

      {error ? (
        <p className="mt-6 border border-danger/40 bg-danger/10 px-4 py-3 font-body text-[13px] text-danger">
          Couldn&apos;t load products — the Catalog service may be unreachable.
        </p>
      ) : (
        <>
          <p className="mt-4 font-body text-[12px] text-fg-3">
            {all.length} product{all.length === 1 ? "" : "s"}
          </p>
          <div className="mt-2 overflow-hidden border border-border bg-surface clip-cyber">
            <table className="w-full text-left">
              <thead>
                <tr className="border-b border-border font-display text-[10px] uppercase tracking-[0.1em] text-fg-3">
                  <th className="px-4 py-3 font-semibold">Product</th>
                  <th className="px-4 py-3 font-semibold">SKU</th>
                  <th className="px-4 py-3 font-semibold">Brand</th>
                  <th className="px-4 py-3 text-right font-semibold">Price</th>
                  <th className="px-4 py-3 font-semibold">Stock</th>
                  <th className="px-4 py-3 text-right font-semibold">Actions</th>
                </tr>
              </thead>
              <tbody className="font-body text-[13px] text-fg-1">
                {products.length === 0 ? (
                  <tr>
                    <td colSpan={6} className="px-4 py-8 text-center text-fg-3">
                      No products.
                    </td>
                  </tr>
                ) : (
                  products.map((p) => (
                    <tr
                      key={p.id}
                      className="border-b border-border/50 last:border-0 hover:bg-elevated"
                    >
                      <td className="max-w-[280px] truncate px-4 py-3" title={p.name}>
                        {p.name}
                      </td>
                      <td className="px-4 py-3 font-mono text-fg-2">{p.sku}</td>
                      <td className="px-4 py-3 text-fg-2">{p.brand}</td>
                      <td className="px-4 py-3 text-right font-mono">
                        {formatCents(p.price_cents, p.currency)}
                      </td>
                      <td className="px-4 py-3">
                        <StockStatusBadge status={p.stock_status} />
                      </td>
                      <td className="px-4 py-3">
                        <div className="flex items-center justify-end gap-3">
                          <Link
                            href={`/products/${p.id}/edit`}
                            aria-label={`Edit ${p.name}`}
                            className="text-fg-3 transition-colors hover:text-primary"
                          >
                            <Pencil className="size-4" />
                          </Link>
                          <DeleteProductButton productId={p.id} />
                        </div>
                      </td>
                    </tr>
                  ))
                )}
              </tbody>
            </table>
          </div>
          <Pagination basePath="/products" params={{}} page={page} totalPages={totalPages} />
        </>
      )}
    </div>
  );
}

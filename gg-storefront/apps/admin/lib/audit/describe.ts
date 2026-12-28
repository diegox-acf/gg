import { formatCents } from "../format.ts";
import type { AuditEntry } from "./log.ts";

// Turns an audit entry into words. Pure, so it runs under `node --test`.
// Details come from three services as plain JSON: anything unexpected is left out, never thrown.

const ACTIONS: Record<string, string> = {
  "product.created": "Product created",
  "product.updated": "Product edited",
  "product.deleted": "Product deleted",
  "image.uploaded": "Image uploaded",
  "image.deleted": "Image deleted",
  "stock.restocked": "Restocked",
  "order.cancel_requested": "Refund requested",
  "order.cancelled": "Order cancelled",
  "order.refund_failed": "Refund failed",
};

// In the order they are listed. Long values are only named, not shown.
const FIELDS: [name: string, label: string, long?: boolean][] = [
  ["price_cents", "Price"],
  ["currency", "Currency"],
  ["stock_status", "Stock status"],
  ["name", "Name"],
  ["brand", "Brand"],
  ["sku", "SKU"],
  ["slug", "Slug"],
  ["category_id", "Category"],
  ["description", "Description", true],
  ["specs", "Specs", true],
];

export function actionLabel(action: string): string {
  return ACTIONS[action] ?? action;
}

export function actorLabel(entry: Pick<AuditEntry, "actor_id" | "actor_email">): string {
  return entry.actor_email ?? (entry.actor_id === "system" ? "System" : entry.actor_id);
}

function record(value: unknown): Record<string, unknown> {
  return value !== null && typeof value === "object" ? (value as Record<string, unknown>) : {};
}

function price(cents: unknown): string | null {
  return typeof cents === "number" ? formatCents(cents) : null;
}

function join(parts: (string | null | undefined | false)[]): string {
  return parts.filter(Boolean).join(" · ");
}

function describeChanges(changes: Record<string, unknown>): string {
  return join(
    FIELDS.map(([name, label, long]) => {
      if (!(name in changes)) return null;
      if (long) return `${label} changed`;
      const { old, new: now } = record(changes[name]);
      const show = (v: unknown) => (name === "price_cents" ? price(v) : null) ?? String(v || "none");
      return `${label} ${show(old)} → ${show(now)}`;
    }),
  );
}

/** "refund_failed:expired_or_canceled_card" → "Expired or canceled card" */
export function describeRefundFailure(reason: unknown): string | null {
  if (typeof reason !== "string") return null;
  const colon = reason.indexOf(":");
  const code = colon < 0 ? "" : reason.slice(colon + 1);
  const words = (code || "no reason given").replaceAll("_", " ");
  return reason.startsWith("refund_rejected")
    ? `Stripe refused it: ${words}`
    : words.charAt(0).toUpperCase() + words.slice(1);
}

/** One line on what changed. Empty when the action says it all. */
export function summarize(entry: Pick<AuditEntry, "action" | "details">): string {
  const d = record(entry.details);
  const attempt = typeof d.attempt === "number" && d.attempt > 1 && `Attempt ${d.attempt}`;

  switch (entry.action) {
    case "product.created":
    case "product.deleted": {
      const product = record(d.product);
      return join([price(product.price_cents), product.sku ? `SKU ${product.sku}` : null]);
    }
    case "product.updated":
      return describeChanges(record(d.changes));
    case "image.uploaded":
    case "image.deleted":
      return typeof d.image_key === "string" ? d.image_key : "";
    case "stock.restocked":
      return `+${d.quantity} → ${d.available} available`;
    case "order.cancel_requested": {
      const currency = typeof d.currency === "string" ? d.currency : undefined;
      const amount = typeof d.amount_cents === "number" && formatCents(d.amount_cents, currency);
      return join([amount, typeof d.reason === "string" && `“${d.reason}”`, attempt]);
    }
    case "order.cancelled":
      return "Refund completed";
    case "order.refund_failed":
      return join([
        describeRefundFailure(d.reason),
        d.after_cancellation === true && "After the order was cancelled",
        attempt,
      ]);
    default:
      return "";
  }
}

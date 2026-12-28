import assert from "node:assert/strict";
import { test } from "node:test";
import { actionLabel, actorLabel, summarize } from "./describe.ts";

const cases: [action: string, details: Record<string, unknown>, expected: string][] = [
  ["product.created", { product: { price_cents: 14900, sku: "GPU-1" } }, "$149.00 · SKU GPU-1"],
  ["product.deleted", { product: { price_cents: 14900, sku: "GPU-1" } }, "$149.00 · SKU GPU-1"],
  [
    "product.updated",
    {
      changes: {
        specs: { old: {}, new: { ram: "16GB" } },
        name: { old: "Old", new: "New" },
        price_cents: { old: 14900, new: 12900 },
      },
    },
    "Price $149.00 → $129.00 · Name Old → New · Specs changed",
  ],
  ["product.updated", { changes: { price_cents: { old: 0, new: 100 } } }, "Price $0.00 → $1.00"],
  ["product.updated", { changes: { brand: { old: "", new: "Asus" } } }, "Brand none → Asus"],
  ["image.uploaded", { image_id: 3, image_key: "gpu.webp" }, "gpu.webp"],
  ["stock.restocked", { quantity: 10, available: 110 }, "+10 → 110 available"],
  [
    "order.cancel_requested",
    { reason: "changed their mind", amount_cents: 18214, currency: "USD", attempt: 1 },
    "$182.14 · “changed their mind”",
  ],
  [
    "order.cancel_requested",
    { reason: "again", amount_cents: 18214, currency: "USD", attempt: 2 },
    "$182.14 · “again” · Attempt 2",
  ],
  ["order.cancelled", { refund_id: "re_1" }, "Refund completed"],
  [
    "order.refund_failed",
    { reason: "refund_failed:expired_or_canceled_card", attempt: 1 },
    "Expired or canceled card",
  ],
  [
    "order.refund_failed",
    { reason: "refund_rejected:charge_already_refunded", attempt: 2 },
    "Stripe refused it: charge already refunded · Attempt 2",
  ],
  ["order.refund_failed", { reason: "refund_failed", attempt: 1 }, "No reason given"],
  [
    "order.refund_failed",
    { reason: "refund_failed:declined", attempt: 1, after_cancellation: true },
    "Declined · After the order was cancelled",
  ],
  ["something.new", { a: 1 }, ""],
  ["product.updated", {}, ""],
];

for (const [action, details, expected] of cases) {
  test(`${action}: ${expected || "(empty)"}`, () => {
    assert.equal(summarize({ action, details }), expected);
  });
}

test("labels fall back to the raw value", () => {
  assert.equal(actionLabel("stock.restocked"), "Restocked");
  assert.equal(actionLabel("something.new"), "something.new");
  assert.equal(actorLabel({ actor_id: "id-1", actor_email: "a@example.test" }), "a@example.test");
  assert.equal(actorLabel({ actor_id: "id-1", actor_email: null }), "id-1");
  assert.equal(actorLabel({ actor_id: "system", actor_email: null }), "System");
});

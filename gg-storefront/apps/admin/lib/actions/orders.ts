"use server";

import { revalidatePath } from "next/cache";
import {
  cancelOrder,
  getOrder,
  OrderCancelError,
  type OrderStatus,
} from "@/lib/orders/admin-client";

export interface CancelOrderResult {
  ok: boolean;
  error?: string;
}

const MAX_REASON = 500; // Orders rejects anything longer

function errorMessage(e: unknown): string {
  if (e instanceof OrderCancelError) {
    if (e.status === 409) return "This order can no longer be cancelled.";
    if (e.status === 502) return "Stripe refused the refund, so the order was not cancelled.";
  }
  // A timeout or an unexpected error: the refund may have gone through, so don't claim it didn't.
  return "Couldn't confirm the cancellation. Check the order status before trying again.";
}

/** Current status, for polling. Null when it can't be read, so the caller can just try again. */
export async function getOrderStatusAction(id: number): Promise<OrderStatus | null> {
  try {
    return (await getOrder(id)).status;
  } catch {
    return null;
  }
}

// Admin cancel & refund. Pages are role-gated by the (admin) layout, and the backend
// re-checks the admin role via the forwarded X-User-Roles header (ADR-022).
export async function cancelOrderAction(id: number, reason: string): Promise<CancelOrderResult> {
  const trimmed = reason.trim();
  if (!Number.isInteger(id) || id <= 0) return { ok: false, error: "Invalid order." };
  if (!trimmed) return { ok: false, error: "Enter a reason." };
  if (trimmed.length > MAX_REASON) {
    return { ok: false, error: `Keep the reason under ${MAX_REASON} characters.` };
  }

  let result: CancelOrderResult = { ok: true };
  try {
    await cancelOrder(id, trimmed);
  } catch (e) {
    result = { ok: false, error: errorMessage(e) };
  }
  // On failure too: the page should show whatever status the order is really in.
  revalidatePath(`/orders/${id}`);
  revalidatePath("/orders");
  revalidatePath("/");
  return result;
}

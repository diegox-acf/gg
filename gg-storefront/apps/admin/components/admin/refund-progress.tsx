"use client";

import { useEffect } from "react";
import { useRouter } from "next/navigation";
import { getOrderStatusAction } from "@/lib/actions/orders";

const FIRST_DELAY_MS = 2_000;
const MAX_DELAY_MS = 30_000;

/**
 * Shown while an order is REFUNDING. Polls the status and re-renders the page once it changes.
 * It backs off because a refund usually settles in seconds but can stay pending for days.
 */
export function RefundProgress({ orderId }: { orderId: number }) {
  const router = useRouter();

  useEffect(() => {
    let active = true;
    let delay = FIRST_DELAY_MS;
    const tick = async () => {
      // null means the status couldn't be read: keep the page as it is and try again.
      const status = document.hidden ? null : await getOrderStatusAction(orderId).catch(() => null);
      if (!active) return;
      if (status && status !== "REFUNDING") router.refresh();
      delay = Math.min(delay * 1.5, MAX_DELAY_MS);
      timer = setTimeout(tick, delay);
    };
    let timer = setTimeout(tick, delay);
    return () => {
      active = false;
      clearTimeout(timer);
    };
  }, [orderId, router]);

  return (
    <p role="status" className="mt-4 font-body text-[13px] text-warning">
      Refund in progress. This page updates when Stripe confirms it.
    </p>
  );
}

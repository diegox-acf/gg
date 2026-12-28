import { Badge, type BadgeVariant } from "@gg/ui";
import type { OrderStatus } from "@/lib/orders/admin-client";

// In-flight saga states share the "pending" (amber) look; terminal states get their
// own colors. The real status name is always shown as the label.
const VARIANT: Record<OrderStatus, BadgeVariant> = {
  PENDING: "pending",
  RESERVING: "pending",
  PAYING: "pending",
  CONFIRMED: "confirmed",
  FAILED: "failed",
  REFUNDING: "pending",
  CANCELLED: "neutral",
};

/** `refundFailure`: the order's own field. Set, it means the customer is still owed the refund. */
export function OrderStatusBadge({
  status,
  refundFailure,
}: {
  status: OrderStatus;
  refundFailure?: string | null;
}) {
  return (
    <span className="inline-flex flex-wrap items-center gap-1.5">
      <Badge variant={VARIANT[status]} label={status} />
      {refundFailure && <Badge variant="failed" label="REFUND FAILED" />}
    </span>
  );
}

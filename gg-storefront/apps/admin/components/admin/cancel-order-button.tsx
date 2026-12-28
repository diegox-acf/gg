"use client";

import { useState, useTransition } from "react";
import { Button } from "@gg/ui";
import { cancelOrderAction } from "@/lib/actions/orders";

// Two-step on purpose: the first click only opens an inline panel stating the refund amount.
// On success the server action's revalidatePath re-renders the page, which swaps this for the
// "refund in progress" note.
export function CancelOrderButton({
  orderId,
  refundAmount,
}: {
  orderId: number;
  refundAmount: string;
}) {
  const [open, setOpen] = useState(false);
  const [reason, setReason] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [pending, startTransition] = useTransition();

  if (!open) {
    return (
      <Button
        type="button"
        variant="secondary"
        size="sm"
        onClick={() => setOpen(true)}
        className="border-danger/60 text-danger hover:border-danger hover:bg-danger-muted hover:text-danger"
      >
        Cancel &amp; Refund
      </Button>
    );
  }

  function close() {
    setOpen(false);
    setError(null);
  }

  function submit(e: React.FormEvent) {
    e.preventDefault();
    setError(null);
    startTransition(async () => {
      const res = await cancelOrderAction(orderId, reason);
      if (res.ok) close();
      else setError(res.error ?? "Failed");
    });
  }

  return (
    <form
      onSubmit={submit}
      className="group border border-danger/40 bg-danger-muted px-5 py-4 clip-cyber-sm"
    >
      <p className="font-body text-[13px] leading-relaxed text-fg-1">
        Refund <span className="font-mono font-bold">{refundAmount}</span>
        {" to the customer's card and return the items to stock. This can't be undone."}
      </p>

      <label
        htmlFor="cancel-reason"
        className="mt-4 mb-[6px] block font-display text-[9px] font-semibold uppercase tracking-[0.12em] text-fg-3 transition-colors group-focus-within:text-primary"
      >
        Reason
      </label>
      <textarea
        id="cancel-reason"
        rows={2}
        required
        autoFocus
        maxLength={500}
        value={reason}
        onChange={(e) => setReason(e.target.value)}
        disabled={pending}
        className="w-full border border-border bg-elevated px-[14px] py-[10px] font-body text-[13px] text-fg-1 outline-none transition-colors focus:border-primary disabled:opacity-50 clip-cyber-input"
      />

      {error && (
        <p role="alert" className="mt-2 font-body text-[12px] text-danger">
          {error}
        </p>
      )}

      <div className="mt-3 flex flex-wrap gap-2">
        <Button type="submit" variant="danger" size="sm" disabled={pending || !reason.trim()}>
          {pending ? "Refunding…" : `Refund ${refundAmount}`}
        </Button>
        <Button type="button" variant="secondary" size="sm" onClick={close} disabled={pending}>
          Keep Order
        </Button>
      </div>
    </form>
  );
}

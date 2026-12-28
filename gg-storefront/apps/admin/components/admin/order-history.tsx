import { actionLabel, actorLabel, summarize } from "@/lib/audit/describe";
import type { SourcedEntry } from "@/lib/audit/log";
import { formatDateTime } from "@/lib/format";

/** What admins did to this order and how it turned out. Null entries: the log couldn't be read. */
export function OrderHistory({ entries }: { entries: SourcedEntry[] | null }) {
  return (
    <section className="mt-6 border border-border bg-surface px-5 py-4 clip-cyber-sm">
      <h2 className="font-display text-[11px] font-bold uppercase tracking-[0.1em] text-fg-2">
        History
      </h2>
      {entries === null ? (
        <p className="mt-3 font-body text-[13px] text-danger">
          Couldn&apos;t load this order&apos;s history.
        </p>
      ) : entries.length === 0 ? (
        <p className="mt-3 font-body text-[13px] text-fg-3">No changes recorded for this order.</p>
      ) : (
        <ol className="mt-3 divide-y divide-border/50 font-body text-[13px]">
          {entries.map((e) => (
            <li key={e.id} className="flex flex-wrap justify-between gap-x-6 gap-y-1 py-2">
              <div className="min-w-0 [overflow-wrap:anywhere]">
                <span className="text-fg-1">{actionLabel(e.action)}</span>
                <span className="ml-3 text-fg-2">{summarize(e)}</span>
              </div>
              <span className="text-fg-3">
                {actorLabel(e)} · {formatDateTime(e.occurred_at)}
              </span>
            </li>
          ))}
        </ol>
      )}
    </section>
  );
}

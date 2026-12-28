import Link from "next/link";
import { cn } from "@gg/ui";
import { fetchAuditLog } from "@/lib/audit/admin-client";
import { actionLabel, actorLabel, summarize } from "@/lib/audit/describe";
import { AUDIT_SOURCES, parseCursors, type AuditCursors, type AuditSource } from "@/lib/audit/log";
import { formatDateTime } from "@/lib/format";

const SERVICE_NAMES: Record<AuditSource, string> = {
  catalog: "Catalog",
  inventory: "Inventory",
  orders: "Orders",
};

const listFormat = new Intl.ListFormat("en-US");

function href(service: AuditSource | undefined, cursors: AuditCursors = {}): string {
  const qs = new URLSearchParams();
  if (service) qs.set("service", service);
  for (const [source, cursor] of Object.entries(cursors)) qs.set(source, String(cursor));
  const q = qs.toString();
  return q ? `/audit?${q}` : "/audit";
}

// Every admin change, merged from the three services' own logs (ADR-024). A service that is
// down is named, and the others still show.
export default async function AuditPage({
  searchParams,
}: {
  searchParams: Promise<Record<string, string | string[] | undefined>>;
}) {
  const sp = await searchParams;
  const service = AUDIT_SOURCES.find((s) => s === sp.service);
  const cursors = parseCursors(sp);
  const { entries, next, missing } = await fetchAuditLog(cursors, service);

  const nothingLoaded = entries.length === 0 && missing.length > 0;
  const pagerCls =
    "px-3 py-2 font-display text-[11px] font-semibold uppercase tracking-[0.1em] border border-border-strong transition-colors clip-cyber-xs hover:border-primary hover:text-primary";

  return (
    <div>
      <h1 className="font-display text-[22px] font-extrabold uppercase tracking-[0.06em] text-fg-1">
        Audit Log
      </h1>
      <p className="mt-1 font-body text-[13px] text-fg-3">Admin changes and refund outcomes, newest first.</p>

      <div className="mt-5 flex flex-wrap gap-2">
        {[undefined, ...AUDIT_SOURCES].map((s) => (
          <Link
            key={s ?? "all"}
            href={href(s)}
            aria-current={service === s ? "true" : undefined}
            className={cn(
              "px-3 py-[6px] font-display text-[10px] font-semibold uppercase tracking-[0.1em] border transition-colors clip-cyber-xs",
              service === s
                ? "border-primary bg-primary/10 text-primary"
                : "border-border text-fg-3 hover:border-border-strong hover:text-fg-1",
            )}
          >
            {s ? SERVICE_NAMES[s] : "All"}
          </Link>
        ))}
      </div>

      {missing.length > 0 && (
        <p
          role="alert"
          className="mt-6 border border-danger/40 bg-danger/10 px-4 py-3 font-body text-[13px] text-danger"
        >
          Couldn&apos;t load changes from {listFormat.format(missing.map((s) => SERVICE_NAMES[s]))}.
          {!nothingLoaded && " The list below is incomplete."}
        </p>
      )}

      {!nothingLoaded && (
        <div className="mt-6 overflow-x-auto border border-border bg-surface clip-cyber">
          <table className="w-full text-left">
            <thead>
              <tr className="border-b border-border font-display text-[10px] uppercase tracking-[0.1em] text-fg-3">
                <th className="px-4 py-3 font-semibold">Time</th>
                <th className="px-4 py-3 font-semibold">Admin</th>
                <th className="px-4 py-3 font-semibold">Action</th>
                <th className="px-4 py-3 font-semibold">Item</th>
                <th className="px-4 py-3 font-semibold">Details</th>
              </tr>
            </thead>
            <tbody className="font-body text-[13px] text-fg-1">
              {entries.length === 0 ? (
                <tr>
                  <td colSpan={5} className="px-4 py-8 text-center text-fg-3">
                    No changes recorded yet.
                  </td>
                </tr>
              ) : (
                entries.map((e) => (
                  <tr
                    key={`${e.source}-${e.id}`}
                    className="border-b border-border/50 align-top last:border-0 hover:bg-elevated"
                  >
                    <td className="whitespace-nowrap px-4 py-3 text-fg-2">
                      {formatDateTime(e.occurred_at)}
                    </td>
                    <td
                      className="max-w-[180px] truncate px-4 py-3 text-fg-2"
                      title={actorLabel(e)}
                    >
                      {actorLabel(e)}
                    </td>
                    <td className="whitespace-nowrap px-4 py-3">{actionLabel(e.action)}</td>
                    <td className="px-4 py-3">
                      {e.entity_type === "order" ? (
                        <Link
                          href={`/orders/${e.entity_id}`}
                          className="whitespace-nowrap font-mono text-primary hover:underline"
                        >
                          {e.entity_label}
                        </Link>
                      ) : (
                        e.entity_label
                      )}
                    </td>
                    <td className="px-4 py-3 text-fg-2 [overflow-wrap:anywhere]">
                      {summarize(e)}
                    </td>
                  </tr>
                ))
              )}
            </tbody>
          </table>
        </div>
      )}

      {(next || Object.keys(cursors).length > 0) && (
        <div className="mt-5 flex items-center justify-between">
          {Object.keys(cursors).length > 0 ? (
            <Link href={href(service)} className={pagerCls}>
              Newest
            </Link>
          ) : (
            <span />
          )}
          {next && (
            <Link href={href(service, next)} className={pagerCls}>
              Older
            </Link>
          )}
        </div>
      )}
    </div>
  );
}

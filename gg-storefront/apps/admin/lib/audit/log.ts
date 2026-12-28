// The audit log is three logs: Catalog, Inventory and Orders each keep their own (ADR-024).
// This merges a page of each into one list. Pure, so it runs under `node --test`.

export const AUDIT_SOURCES = ["catalog", "inventory", "orders"] as const;

export type AuditSource = (typeof AUDIT_SOURCES)[number];

export interface AuditEntry {
  id: number;
  occurred_at: string;
  actor_id: string;
  actor_email: string | null;
  action: string;
  entity_type: string;
  entity_id: number;
  entity_label: string;
  details: Record<string, unknown>;
  trace_id: string | null;
}

export interface AuditPage {
  entries: AuditEntry[];
  next_before: number | null;
}

/** Ids are only unique within a service, so a merged entry says which one it came from. */
export type SourcedEntry = AuditEntry & { source: AuditSource };

/** Where each service's next page starts: before this id, or "end" when it has no more. */
export type AuditCursors = Partial<Record<AuditSource, number | "end">>;

export interface MergedAudit {
  entries: SourcedEntry[];
  /** Cursors for the next page, null when there is nothing older to show. */
  next: AuditCursors | null;
}

/**
 * Merges one page per service, newest first. Each page must hold up to `limit` entries.
 *
 * A service missing from `pages` couldn't be read. It keeps its cursor, so whatever it would
 * have contributed shows up on a later page instead of being skipped.
 */
export function mergeAuditPages(
  pages: Partial<Record<AuditSource, AuditPage>>,
  cursors: AuditCursors,
  limit: number,
): MergedAudit {
  const queues = AUDIT_SOURCES.flatMap((source) => {
    const page = pages[source];
    return page ? [{ source, page, taken: 0 }] : [];
  });

  // Take the newest head each time rather than sorting everything: a service pages by id, and
  // two overlapping changes can have ids and times in opposite order. Sorting those apart would
  // put an entry on neither page.
  const entries: SourcedEntry[] = [];
  while (entries.length < limit) {
    let newest: (typeof queues)[number] | undefined;
    let newestTime = -Infinity;
    for (const queue of queues) {
      const head = queue.page.entries[queue.taken];
      if (!head) continue;
      const time = Date.parse(head.occurred_at);
      if (!newest || time > newestTime) {
        newest = queue;
        newestTime = time;
      }
    }
    const entry = newest?.page.entries[newest.taken];
    if (!newest || !entry) break;
    entries.push({ ...entry, source: newest.source });
    newest.taken += 1;
  }

  const next: AuditCursors = { ...cursors };
  let more = false;
  for (const { source, page, taken } of queues) {
    if (taken === page.entries.length && page.next_before === null) {
      next[source] = "end";
      continue;
    }
    more = true;
    const last = page.entries[taken - 1];
    if (last) next[source] = last.id;
  }
  return { entries, next: more ? next : null };
}

/** Reads the cursors from the page's query string, ignoring anything malformed. */
export function parseCursors(params: Record<string, string | string[] | undefined>): AuditCursors {
  const cursors: AuditCursors = {};
  for (const source of AUDIT_SOURCES) {
    const value = params[source];
    if (value === "end") cursors[source] = "end";
    else if (typeof value === "string" && /^[1-9]\d{0,14}$/.test(value)) {
      cursors[source] = Number(value);
    }
  }
  return cursors;
}

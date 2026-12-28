import assert from "node:assert/strict";
import { test } from "node:test";
import {
  mergeAuditPages,
  parseCursors,
  type AuditCursors,
  type AuditPage,
  type AuditSource,
} from "./log.ts";

type Row = [id: number, second: number];

const entry = ([id, second]: Row) => ({
  id,
  occurred_at: new Date(Date.UTC(2026, 11, 28, 12, 0, second)).toISOString(),
  actor_id: "admin-1",
  actor_email: null,
  action: "x",
  entity_type: "x",
  entity_id: 1,
  entity_label: "x",
  details: {},
  trace_id: null,
});

/** Answers like a service: newest id first, `limit` at most, next_before only when there is more. */
function serve(rows: Row[], cursor: number | "end" | undefined, limit: number): AuditPage {
  const older = rows
    .filter(([id]) => typeof cursor !== "number" || id < cursor)
    .sort((a, b) => b[0] - a[0]);
  const entries = older.slice(0, limit).map(entry);
  return { entries, next_before: older.length > limit ? (entries.at(-1)?.id ?? null) : null };
}

/** Follows the cursors to the end, returning each page as "source:id" strings. */
function readAll(
  logs: Partial<Record<AuditSource, Row[]>>,
  limit: number,
  down: (page: number) => AuditSource[] = () => [],
): string[][] {
  const seen: string[][] = [];
  let cursors: AuditCursors | null = {};
  while (cursors && seen.length < 20) {
    const pages: Partial<Record<AuditSource, AuditPage>> = {};
    for (const [source, rows] of Object.entries(logs) as [AuditSource, Row[]][]) {
      if (cursors[source] === "end" || down(seen.length).includes(source)) continue;
      pages[source] = serve(rows, cursors[source], limit);
    }
    const merged = mergeAuditPages(pages, cursors, limit);
    seen.push(merged.entries.map((e) => `${e.source}:${e.id}`));
    cursors = merged.next;
  }
  return seen;
}

test("merges the three logs newest first, across pages", () => {
  const logs = {
    catalog: [[1, 10], [2, 40], [3, 50]] as Row[],
    inventory: [[1, 20], [2, 60]] as Row[],
    orders: [[1, 30]] as Row[],
  };
  assert.deepEqual(readAll(logs, 2), [
    ["inventory:2", "catalog:3"],
    ["catalog:2", "orders:1"],
    ["inventory:1", "catalog:1"],
  ]);
});

test("a service with nothing on this page still appears on a later one", () => {
  const logs = {
    catalog: [[1, 40], [2, 50], [3, 60]] as Row[],
    orders: [[9, 1]] as Row[],
  };
  assert.deepEqual(readAll(logs, 2), [["catalog:3", "catalog:2"], ["catalog:1", "orders:9"]]);
});

test("shows every entry once when ids and times disagree", () => {
  // Two overlapping changes: id 2 was written second but its transaction began first.
  const logs = {
    catalog: [[1, 30], [2, 10], [3, 40]] as Row[],
    inventory: [[1, 20], [2, 35]] as Row[],
  };
  const seen = readAll(logs, 2).flat();
  assert.equal(seen.length, 5);
  assert.equal(new Set(seen).size, 5);
});

test("a service that is down for one page catches up on the next", () => {
  const logs = {
    catalog: [[1, 10], [2, 20], [3, 30]] as Row[],
    orders: [[1, 25]] as Row[],
  };
  const pages = readAll(logs, 2, (page) => (page === 0 ? ["orders"] : []));
  assert.deepEqual(pages, [["catalog:3", "catalog:2"], ["orders:1", "catalog:1"]]);
});

test("an exactly full last page has no next page", () => {
  const logs = { catalog: [[1, 10], [2, 20]] as Row[] };
  assert.deepEqual(readAll(logs, 2), [["catalog:2", "catalog:1"]]);
});

test("no entries, or no service answering, gives an empty page and no next", () => {
  assert.deepEqual(mergeAuditPages({ catalog: serve([], undefined, 2) }, {}, 2), {
    entries: [],
    next: null,
  });
  assert.deepEqual(mergeAuditPages({}, { catalog: 5 }, 2), { entries: [], next: null });
});

test("parseCursors keeps valid cursors and ignores the rest", () => {
  assert.deepEqual(parseCursors({ catalog: "12", inventory: "end", orders: "0", page: "3" }), {
    catalog: 12,
    inventory: "end",
  });
  assert.deepEqual(parseCursors({ catalog: "-1", inventory: "1e3", orders: ["1", "2"] }), {});
});

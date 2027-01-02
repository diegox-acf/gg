import assert from "node:assert/strict";
import { test } from "node:test";
import { collectPages } from "./pages.ts";

test("follows the tokens until the last page", async () => {
  const pages: Record<string, { items: number[]; next: string }> = {
    "": { items: [1, 2], next: "2" },
    "2": { items: [3, 4], next: "4" },
    "4": { items: [5], next: "" },
  };
  const asked: string[] = [];
  const all = await collectPages(async (token) => {
    asked.push(token);
    return pages[token]!;
  });
  assert.deepEqual(all, [1, 2, 3, 4, 5]);
  assert.deepEqual(asked, ["", "2", "4"]);
});

test("stops if the server keeps sending the same page", async () => {
  let calls = 0;
  const loop = collectPages(async () => {
    calls += 1;
    return { items: [1], next: "1" };
  });
  await assert.rejects(loop, /did not advance/);
  assert.equal(calls, 2);
});

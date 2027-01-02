import assert from "node:assert/strict";
import { test } from "node:test";
import { parsePriceCents } from "./price.ts";

test("turns dollars into exact cents", () => {
  const cases: Record<string, number> = {
    "0": 0,
    "149": 14900,
    "149.9": 14990,
    "1.15": 115,
    "1999.99": 199999,
    " 20 ": 2000,
    ".5": 50,
  };
  for (const [text, cents] of Object.entries(cases)) {
    assert.equal(parsePriceCents(text), cents, text);
  }
});

test("rejects anything that isn't a price", () => {
  for (const text of ["", "   ", ".", "-1", "1e3", "0x10", "1,000", "1.999", "free", "9".repeat(20)]) {
    assert.equal(parsePriceCents(text), null, JSON.stringify(text));
  }
});

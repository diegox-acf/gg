import assert from "node:assert/strict";
import { test } from "node:test";
import { attemptFor } from "./checkout-attempt.ts";

test("clicking again with the same cart keeps the key", () => {
  const first = attemptFor(null, "cart A");
  assert.equal(attemptFor(first, "cart A").key, first.key);
});

test("a changed cart, or a finished attempt, gets a new key", () => {
  const first = attemptFor(null, "cart A");
  assert.notEqual(attemptFor(first, "cart B").key, first.key);
  assert.notEqual(attemptFor(null, "cart A").key, first.key);
});

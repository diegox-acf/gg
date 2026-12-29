import assert from "node:assert/strict";
import { test } from "node:test";
import { safeRedirectPath } from "./redirect.ts";

test("keeps a path inside the app", () => {
  for (const path of ["/", "/account/orders", "/category/gpu?sort=price#top"]) {
    assert.equal(safeRedirectPath(path), path);
  }
});

test("sends everything else to the home page", () => {
  const unsafe = [
    null,
    undefined,
    "",
    "account",
    "https://evil.example",
    "//evil.example",
    "/\\evil.example",
    "\\\\evil.example",
    "/\t/evil.example", // browsers drop tabs and newlines before reading a URL
    "/\n/evil.example",
    "/.//evil.example",
    "javascript:alert(1)",
    "java\nscript:alert(1)",
    " https://evil.example",
    "//",
  ];
  for (const value of unsafe) {
    assert.equal(safeRedirectPath(value), "/", JSON.stringify(value));
  }
});

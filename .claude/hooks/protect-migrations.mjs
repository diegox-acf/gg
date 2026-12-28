// PreToolUse hook: refuses to edit a migration that is already on main. Databases have applied it,
// so a change would never run there (or would fail Flyway's checksum). New migrations are fine.
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { relative } from "node:path";

const root = process.env.CLAUDE_PROJECT_DIR ?? process.cwd();
const file = JSON.parse(readFileSync(0, "utf8")).tool_input?.file_path ?? "";
const path = relative(root, file).replaceAll("\\", "/");

const onMain = (branch) => {
  try {
    execFileSync("git", ["cat-file", "-e", `${branch}:${path}`], { cwd: root, stdio: "ignore" });
    return true;
  } catch {
    return false;
  }
};

if (/(^|\/)migrations?\/[^/]+\.sql$/.test(path) && ["main", "origin/main"].some(onMain)) {
  console.error(`${path} is already on main, so databases have applied it. Add a new migration instead.`);
  process.exit(2);
}

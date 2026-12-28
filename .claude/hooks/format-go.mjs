// PostToolUse hook: formats a Go file after it is edited. A syntax error is reported back.
import { spawnSync } from "node:child_process";
import { readFileSync } from "node:fs";

const file = JSON.parse(readFileSync(0, "utf8")).tool_input?.file_path ?? "";

if (file.endsWith(".go")) {
  const { status, stderr } = spawnSync("gofmt", ["-w", file], { encoding: "utf8" });
  if (status) {
    console.error(stderr);
    process.exit(2);
  }
}

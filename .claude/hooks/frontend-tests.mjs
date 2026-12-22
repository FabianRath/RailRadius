// PostToolUse hook: runs the frontend tests (< 1 s) after an edit of a frontend module or test, and shows Claude the
// failures. The tests run in the checkout the edited file is in, which may be another worktree than the session's.
import { readFileSync } from "node:fs";
import { spawnSync } from "node:child_process";

const { tool_input: input } = JSON.parse(readFileSync(0, "utf8"));
const file = (input?.file_path ?? "").replaceAll("\\", "/");
const root = file.match(/^(.*)\/frontend\/(js|test)\/.*\.js$/)?.[1];
if (!root) process.exit(0);

// Set when this hook itself runs under node --test, and would change the output of the run below
delete process.env.NODE_TEST_CONTEXT;
const run = spawnSync(process.execPath, ["--test", "--test-reporter=dot", "frontend/test/*.test.js"],
  { cwd: root, encoding: "utf8" });
if (run.status !== 0) {
  console.error(`Frontend tests fail after this edit:\n${(run.stdout + run.stderr).slice(-4000)}`);
  process.exit(2);
}

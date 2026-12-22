// Tests of the Claude Code hooks in .claude/hooks/: node --test scripts/test/claude-hooks-test.mjs
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

function runHook(name, toolInput) {
  const hook = fileURLToPath(new URL(`../../.claude/hooks/${name}`, import.meta.url));
  return spawnSync(process.execPath, [hook], { input: JSON.stringify({ tool_input: toolInput }), encoding: "utf8" });
}

for (const command of [
  "git push --force",
  "git push -f",
  "git push -uf origin x",
  "git push origin x --force",
  "git push --force-with-lease origin x",
  "git push origin +x:x",
  "git push --mirror",
  "cd /e/repo && git push origin x -f",
  "git -C ../other push -f",
  "git push \\\n  --force",
  "echo $(git push -f)",
]) {
  test(`a forced push is refused: ${JSON.stringify(command)}`, () => {
    const { status, stderr } = runHook("block-force-push.mjs", { command });
    assert.equal(status, 2);
    assert.match(stderr, /not allowed/);
  });
}

for (const command of [
  "git push",
  "git push -u origin fix-force-layout",
  "git push origin HEAD:refs/heads/x",
  "git commit -m \"Explain why push -f is refused\"",
  "git fetch -f origin && git push",
  "rm -f x; git push",
  "git log -- push -f",
]) {
  test(`another command passes: ${command}`, () => {
    assert.equal(runHook("block-force-push.mjs", { command }).status, 0);
  });
}

function withFrontend(testBody, check) {
  const root = mkdtempSync(join(tmpdir(), "claude-hooks-"));
  try {
    mkdirSync(join(root, "frontend", "test"), { recursive: true });
    writeFileSync(join(root, "frontend", "test", "a.test.js"),
      `require("node:test").test("the rule holds", () => { ${testBody} });`);
    check(root);
  } finally {
    rmSync(root, { recursive: true });
  }
}

test("a failing frontend test is reported after an edit of a module", () => {
  withFrontend("throw new Error('broken rule')", root => {
    const { status, stderr } = runHook("frontend-tests.mjs", { file_path: join(root, "frontend", "js", "map.js") });
    assert.equal(status, 2);
    assert.match(stderr, /broken rule/);
  });
});

test("passing frontend tests stay silent", () => {
  withFrontend("", root => {
    const { status, stderr } = runHook("frontend-tests.mjs", { file_path: join(root, "frontend", "js", "map.js") });
    assert.equal(status, 0);
    assert.equal(stderr, "");
  });
});

test("an edit outside the frontend's modules runs no tests", () => {
  withFrontend("throw new Error('broken rule')", root => {
    for (const path of ["frontend/css/app.css", "frontend/vendor/v1/maplibre-gl.js", "backend/pom.xml"]) {
      assert.equal(runHook("frontend-tests.mjs", { file_path: join(root, path) }).status, 0);
    }
  });
});

// PreToolUse hook: refuses every spelling of a forced git push. The deny rule in settings.json only matches commands
// that start with "git push --force", so "git push -f", "git push origin x --force" and "cd x && git push -f" pass it.
import { readFileSync } from "node:fs";

function isForced(args) {
  return args.some(arg =>
    /^--(force|mirror)/.test(arg) || /^-[a-zA-Z]*f/.test(arg) || /^\+./.test(arg));
}

function hasForcedPush(command) {
  return command.replace(/\\\r?\n/g, " ").split(/[;&|\n()`]+/).some(part => {
    const words = part.replace(/["']/g, "").trim().split(/\s+/);
    const git = words.findIndex(word => /(^|[\\/])git(\.exe)?$/.test(word));
    const push = words.indexOf("push", git + 1);
    if (git < 0 || push < 0) return false;
    // Only git's own options may stand between, so that `git commit -m "push -f"` is not taken for a push
    const between = words.slice(git + 1, push);
    const onlyOptions = between.every((word, i) =>
      word.startsWith("-") || ["-C", "-c", "--git-dir", "--work-tree"].includes(between[i - 1]));
    return onlyOptions && isForced(words.slice(push + 1));
  });
}

const { tool_input: input } = JSON.parse(readFileSync(0, "utf8"));
if (hasForcedPush(input?.command ?? "")) {
  console.error("Force-pushing is not allowed in this repo. Don't look for another way to do it: tell the user why it "
    + "seems needed and let them decide.");
  process.exit(2);
}

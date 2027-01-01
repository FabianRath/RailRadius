#!/usr/bin/env bash
# Checks lib.sh, which every shell suite sources: without a scratch folder a suite stops before it does anything, and
# never takes the repo for one, as that folder is removed at the end. Tried in a copy.
# Usage: scripts/test/lib-test.sh
source "$(dirname "$0")/lib.sh"
copy=$dir/repo/scripts/test
mkdir -p "$copy"
cp scripts/test/lib.sh "$copy/"
echo 'source "$(dirname "$0")/lib.sh"; echo "the suite runs"' > "$copy/a-test.sh"

code=0
TMPDIR=$dir/missing bash "$copy/a-test.sh" > "$dir/out" 2>&1 || code=$?
[[ -f "$copy/lib.sh" ]] || fail "a suite without a scratch folder removed the repo"
(( code != 0 )) || fail "a suite without a scratch folder passed"
if grep -q 'the suite runs' "$dir/out"; then fail "a suite ran without a scratch folder"; fi

TMPDIR=$dir bash "$copy/a-test.sh" > "$dir/out" 2>&1 || fail "a suite failed: $(cat "$dir/out")"
grep -q 'the suite runs' "$dir/out" || fail "a suite did not run"
[[ -z $(find "$dir" -mindepth 1 -maxdepth 1 -name 'tmp.*') ]] || fail "a suite left its scratch folder"
echo "lib: OK"

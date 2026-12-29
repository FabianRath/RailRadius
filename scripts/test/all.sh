#!/usr/bin/env bash
# Runs every test suite of the scripts side by side, as they mostly wait, and prints each one's output when it is done.
# Usage: scripts/test/all.sh
set -uo pipefail
cd "$(dirname "$0")/../.."
logs=$(mktemp -d)
trap 'rm -rf "$logs"' EXIT

run_suite() { # run_suite <file>
    local name start=$SECONDS code=0
    name=$(basename "$1")
    case "$1" in
        *.mjs) node --test "$1" ;;
        *) bash "$1" ;;
    esac > "$logs/$name" 2>&1 < /dev/null || code=$?
    # In one write, so that two suites that end together do not mix
    printf '%s\n' "$(cat "$logs/$name"; echo "-- $name: exit $code after $((SECONDS - start)) s")"
    return $code
}

pids=()
for suite in scripts/test/*-test.sh scripts/test/*-test.mjs; do
    run_suite "$suite" &
    pids+=($!)
done
failed=0
for pid in "${pids[@]}"; do
    wait "$pid" || failed=$((failed + 1))
done
(( failed == 0 )) || { echo "$failed of ${#pids[@]} suites failed" >&2; exit 1; }
echo "All ${#pids[@]} suites passed"

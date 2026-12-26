#!/usr/bin/env bash
# Checks scripts/data-refresh.sh with a stand-in for java: which steps run, what is released and kept, and the exit code
# a timer sees when nothing is new, a store is held or a step fails. DataRefreshTest checks the steps themselves.
# Usage: scripts/test/data-refresh-test.sh
set -euo pipefail
cd "$(dirname "$0")/../.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
export RAILRADIUS_REFRESH_DIR=$work/refresh RAILRADIUS_JAR=$work/app.jar
dir=$RAILRADIUS_REFRESH_DIR
touch "$RAILRADIUS_JAR"
mkdir "$work/bin"

# Answers each step with the exit code in its variable, and writes what the step would
cat > "$work/bin/java" <<'EOF'
#!/usr/bin/env bash
echo "$*" >> "$CALLS.all"
while [[ $1 != *PropertiesLauncher ]]; do shift; done
echo "$2 ${3:-}" >> "$CALLS"
new=$RAILRADIUS_REFRESH_DIR/new
case $2 in
    feeds) exit "${FEEDS:-0}" ;;
    build) [[ -z "${BUILD_FAILS:-}" ]] || exit 1
           echo "${STORE:-store}" > "$new/gtfs-store.bin"; echo '{}' > "$new/gtfs-store.bin.build.json" ;;
    check) echo report > "$RAILRADIUS_REFRESH_DIR/report.txt"; echo 'old new' > "$new/moved-stations.tsv"
           exit "${CHECK:-0}" ;;
esac
EOF
chmod +x "$work/bin/java"
export CALLS=$work/calls

fail() { echo "FAIL: $1" >&2; exit 1; }
run() { # run <expected exit code> [argument]...
    local expected=$1 code=0
    shift
    : > "$CALLS"
    PATH="$work/bin:$PATH" scripts/data-refresh.sh "$@" > "$work/out" 2>&1 || code=$?
    [[ $code == "$expected" ]] || { cat "$work/out" >&2; fail "exit code $code instead of $expected for '$*'"; }
    [[ ! -e "$dir/lock" ]] || fail "lock left behind"
}
steps() { cut -d' ' -f1 "$CALLS" | paste -sd' '; }
stores() { find "$dir/stores" -mindepth 1 -maxdepth 1 | wc -l; }

FEEDS=3 run 3
[[ $(steps) == feeds ]] || fail "built although nothing is new"
FEEDS=1 run 1
[[ $(steps) == feeds ]] || fail "built although the feeds could not be checked"

STORE=first run 0
[[ $(steps) == "feeds build check" ]] || fail "wrong steps: $(steps)"
[[ $(cat "$dir/outgoing/gtfs-store.bin") == first && $(cat "$dir/outgoing/moved-stations.tsv") == 'old new' ]] \
    || fail "store not staged"
(cd "$dir/outgoing" && sha256sum --quiet -c SHA256SUMS) || fail "wrong checksums"
# Out of memory ends Java with exit code 3, which would pass for "nothing new" from the feeds step
mapfile -t ending < <(tail -n 3 "$CALLS.all" | grep -c -- ExitOnOutOfMemoryError; tail -n 3 "$CALLS.all" | grep ' feeds ' | grep -c ExitOnOutOfMemoryError)
[[ ${ending[*]} == "2 0" ]] || fail "steps that end when out of memory: ${ending[*]} instead of build and check"
sleep 1

# A held store is compared with the released one, stays out of outgoing/, and can be released after a look
CHECK=2 STORE=second run 2 build
grep -q "served-store=.*stores/.*gtfs-store.bin" "$CALLS.all" || fail "not compared with the released store"
[[ $(cat "$dir/outgoing/gtfs-store.bin") == first && $(stores) == 1 ]] || fail "a held store was released"
run 0 release
[[ $(cat "$dir/outgoing/gtfs-store.bin") == second && $(stores) == 2 ]] || fail "held store not released by hand"
run 1 release

BUILD_FAILS=1 run 1 build
[[ $(steps) == build && $(cat "$dir/outgoing/gtfs-store.bin") == second ]] || fail "went on after a failed build"
CHECK=1 run 1 build
[[ $(stores) == 2 ]] || fail "released a store that could not be compared"

for store in third fourth; do sleep 1; STORE=$store run 0 build; done
[[ $(stores) == 3 ]] || fail "$(stores) stores kept instead of 3"

run 0 accept serbia
grep -qx "accept serbia" "$CALLS" || fail "accept not passed on"
run 1 accept
run 1 something

mkdir "$dir/lock"
# This test's own name holds "data-refresh" too
echo $$ > "$dir/lock/pid"
code=0
PATH="$work/bin:$PATH" scripts/data-refresh.sh feeds > /dev/null 2>&1 || code=$?
[[ $code == 1 && -d "$dir/lock" ]] || fail "two runs at once"
echo 999999 > "$dir/lock/pid"
run 0 feeds
# The number of a run that was cut off can belong to another program by now
mkdir "$dir/lock"
sleep 20 > /dev/null 2>&1 & other=$!
echo $other > "$dir/lock/pid"
run 0 feeds
kill $other

rm "$RAILRADIUS_JAR"
echo "the run before" > "$dir/refresh.log"
run 1
! grep -q "the run before" "$dir/refresh.log" || fail "a run that fails at once leaves the log of the one before"

echo "data-refresh: all checks passed"

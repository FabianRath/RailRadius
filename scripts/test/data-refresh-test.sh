#!/usr/bin/env bash
# Checks scripts/data-refresh.sh with a stand-in for java: which steps run, what is released and kept, and the exit code
# a timer sees when nothing is new, a store is held or a step fails. DataRefreshTest checks the steps themselves.
# Usage: scripts/test/data-refresh-test.sh
source "$(dirname "$0")/lib.sh"
work=$dir
export RAILRADIUS_REFRESH_DIR=$work/refresh RAILRADIUS_JAR=$work/app.jar
dir=$RAILRADIUS_REFRESH_DIR
touch "$RAILRADIUS_JAR"
mkdir "$work/bin"

# Answers each step with the exit code in its variable, and writes what the step would
cat > "$work/bin/java" <<'EOF'
#!/bin/bash
echo "$*" >> "$CALLS.all"
while [[ $1 != *PropertiesLauncher ]]; do shift; done
echo "$2 ${3:-}" >> "$CALLS"
new=$RAILRADIUS_REFRESH_DIR/new
case $2 in
    feeds) exit "${FEEDS:-0}" ;;
    build) [[ -z "${BUILD_FAILS:-}" ]] || exit 1
           echo "${STORE:-store}" > "$new/gtfs-store.bin"; echo '{}' > "$new/gtfs-store.bin.build.json"
           echo "flags of ${STORE:-store}" > "$new/gtfs-store-sanity.json" ;;
    check) echo report > "$RAILRADIUS_REFRESH_DIR/report.txt"; echo 'old new' > "$new/moved-stations.tsv"
           exit "${CHECK:-0}" ;;
    updates) [[ -z "${UPDATES_FAIL:-}" ]] || exit 1
          sed 's/^/updates of /' "$new/gtfs-store.bin" > "$new/timetable-updates.zip" ;;
esac
EOF
chmod +x "$work/bin/java"
export CALLS=$work/calls
# Where stub_counting_date writes its stand-in and logs its calls; CALLS above is the java stand-in's log
bin=$work/bin calls=$work/date-calls
stub_counting_date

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
[[ $(steps) == "feeds build check updates" ]] || fail "wrong steps: $(steps)"
[[ $(cat "$dir/outgoing/gtfs-store.bin") == first && $(cat "$dir/outgoing/moved-stations.tsv") == 'old new' ]] \
    || fail "store not staged"
[[ $(cat "$dir/outgoing/timetable-updates.zip") == 'updates of first' ]] || fail "timetable updates not staged with it"
(cd "$dir/outgoing" && sha256sum --quiet -c SHA256SUMS) || fail "wrong checksums"
# Out of memory ends Java with exit code 3, which would pass for "nothing new" from the feeds step
last=$(tail -n 4 "$CALLS.all")
[[ $(grep -c ExitOnOutOfMemoryError <<< "$last") == 3 ]] && ! grep ' feeds ' <<< "$last" | grep -q ExitOn \
    || fail "not all steps but feeds end when out of memory"

# A held store is compared with the released one, stays out of outgoing/, and can be released after a look
CHECK=2 STORE=second run 2 build
[[ $(steps) == "build check" ]] || fail "made updates of a held store: $(steps)"
grep -q "served-store=.*stores/.*gtfs-store.bin" "$CALLS.all" || fail "not compared with the released store"
[[ $(cat "$dir/outgoing/gtfs-store.bin") == first && $(stores) == 1 ]] || fail "a held store was released"
[[ $(cat "$dir/released-store-sanity.json") == "flags of first" ]] || fail "no report of the released store kept"
touch -d '1 day ago' "$dir/new/gtfs-store.bin"
run 0 release
[[ $(cat "$dir/outgoing/gtfs-store.bin") == second && $(stores) == 2 ]] || fail "held store not released by hand"
# By this time a deploy tells a store that was built before the jar
[[ "$dir/outgoing/gtfs-store.bin" -ot "$RAILRADIUS_JAR" ]] || fail "released store does not keep its build's time"
run 1 release

BUILD_FAILS=1 run 1 build
[[ $(steps) == build && $(cat "$dir/outgoing/gtfs-store.bin") == second ]] || fail "went on after a failed build"
CHECK=1 run 1 build
[[ $(stores) == 2 ]] || fail "released a store that could not be compared"
run 1 release
[[ $(cat "$dir/outgoing/gtfs-store.bin") == second ]] || fail "released by hand a store that was never compared"

for store in third fourth; do STORE=$store run 0 build; done
[[ $(stores) == 3 ]] || fail "$(stores) stores kept instead of 3"

# Without timetable updates the store is released all the same, and the report says so
UPDATES_FAIL=1 STORE=fifth run 0 build
[[ $(cat "$dir/outgoing/gtfs-store.bin") == fifth && ! -e "$dir/outgoing/timetable-updates.zip" ]] \
    || fail "a store without updates was not released, or with those of another"
(cd "$dir/outgoing" && sha256sum --quiet -c SHA256SUMS) || fail "wrong checksums without updates"
grep -q "No timetable updates" "$dir/report.txt" || fail "the report does not say that they are missing"

run 0 accept serbia
grep -qx "accept serbia" "$CALLS" || fail "accept not passed on"
run 1 accept
run 1 something

# This test's own name holds "data-refresh" too
echo $$ > "$dir/lock"
code=0
PATH="$work/bin:$PATH" scripts/data-refresh.sh feeds > /dev/null 2>&1 || code=$?
[[ $code == 1 && $(cat "$dir/lock") == $$ ]] || fail "two runs at once"
echo 999999 > "$dir/lock"
run 0 feeds
# The number of a run that was cut off can belong to another program by now
sleep 20 > /dev/null 2>&1 & other=$!
echo $other > "$dir/lock"
run 0 feeds
kill $other

rm "$RAILRADIUS_JAR"
echo "the run before" > "$dir/refresh.log"
run 1
! grep -q "the run before" "$dir/refresh.log" || fail "a run that fails at once leaves the log of the one before"

echo "data-refresh: all checks passed"

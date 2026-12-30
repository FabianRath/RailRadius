#!/usr/bin/env bash
# Checks what scripts/deploy-swap.sh (#182) leaves when it is cut off, runs twice or is killed, and what an undo takes
# along. The rest: deploy-swap-test.sh.
# Usage: scripts/test/deploy-swap-cut-off-test.sh
source "$(dirname "$0")/deploy-swap-setup.sh"
# A server in use, with a data deploy's moved-stations.tsv: without one the undo moves a single file and is never cut off
echo 'new jar' > "$app/railradius.jar"
echo 'store 2' > "$app/data/gtfs-store.bin"
echo 'ids store 2' > "$app/data/moved-stations.tsv"
echo 'new page' > "$app/frontend/index.html"

# Two deploys at once, and the lock of one that was cut off, also when another program has its number by now
lock=$root/var/lib/railradius-deploy/lock
bash -c 'sleep 120; :' deploy-swap > /dev/null 2>&1 & holder=$!
echo $holder > "$lock"
upload gtfs-store.bin 'other store'
! run > /dev/null 2>&1 || fail "two deploys at once"
[[ $(cat "$lock") == "$holder" ]] || fail "a refused deploy took the lock away"
kill $holder
sleep 120 > /dev/null 2>&1 & holder=$!
echo $holder > "$lock"
run > /dev/null
kill $holder
[[ $(store) == 'other store' && ! -e "$lock" ]] || fail "blocked by an old lock"

# Data deploys and undos that are cut off at each step: a working store is always in place, and the undo can be repeated
releases=$root/var/lib/railradius-deploy/data-releases
for step in 1 2 3; do
    rm -f "$incoming"/*
    upload gtfs-store.bin "half store $step" moved-stations.tsv ids rail-tracks.bin tracks
    stops_at mv $step
    ! run > /dev/null 2>&1 || fail "a deploy stopped at file $step reported success"
    rm "$bin/mv"
    [[ -s "$app/data/gtfs-store.bin" ]] || fail "no store after a deploy stopped at file $step"
    # What could not put things back by itself can be put back by hand
    [[ $(store) == 'other store' ]] || run rollback-data > /dev/null
    [[ $(store) == 'other store' ]] || fail "wrong store after a deploy stopped at file $step: $(store)"
done
upload gtfs-store.bin 'last store' moved-stations.tsv 'last ids'
run > /dev/null
stops_at mv 2
! run rollback-data > /dev/null 2>&1 || fail "a stopped undo reported success"
rm "$bin/mv"
[[ -s "$app/data/gtfs-store.bin" ]] || fail "a stopped undo left no store"
run rollback-data > /dev/null
[[ $(store) == 'other store' ]] || fail "an undo run again did not end with the store from before: $(store)"

# Code deploys and rollbacks that are cut off at each step: afterwards the rollback always ends with the files from before
rm -f "$incoming"/*
upload railradius.jar 'jar A' librailradius_engine.so 'engine A'
run > /dev/null
for step in 1 2 3; do
    frontend_tar 'page B'
    upload railradius.jar 'jar B' librailradius_engine.so 'engine B'
    before="$(cat "$app/railradius.jar" "$app/librailradius_engine.so" "$app/frontend/index.html")"
    stops_at mv $step
    ! run > /dev/null 2>&1 || fail "a code deploy stopped at move $step reported success"
    rm "$bin/mv"
    [[ ! -s "$root/var/lib/railradius-deploy/last-deploy" ]] || run rollback > /dev/null
    [[ "$(cat "$app/railradius.jar" "$app/librailradius_engine.so" "$app/frontend/index.html")" == "$before" ]] \
        || fail "a code deploy stopped at move $step was not undone"
done
# Stopped from outside while the app restarts
stub systemctl '[[ $1 != restart || -e "'"$dir"'/stopped" ]] || { touch "'"$dir"'/stopped"; kill -TERM $PPID; sleep 1; }'
upload railradius.jar 'jar C'
! run > /dev/null 2>&1 || fail "a deploy that was stopped reported success"
[[ $(cat "$app/railradius.jar") == 'jar A' ]] || fail "a deploy that was stopped was not undone"
stub systemctl
# A record of the swap script from before 2026-12-24 holds only the names
rm -f "$incoming"/*
upload railradius.jar 'jar D' untimed-lines.json 'lines'
run > /dev/null
printf 'railradius.jar\nuntimed-lines.json\n' > "$root/var/lib/railradius-deploy/last-deploy"
run rollback > /dev/null
[[ $(cat "$app/railradius.jar") == 'jar A' && ! -e "$app/data/untimed-lines.json" ]] || fail "older record not undone"

# Power gone while the app starts on a broken jar, and the same deploy again: the good jar must not be lost
rm -f "$incoming"/*
upload railradius.jar 'broken jar'
stub systemctl '[[ $1 != restart ]] || kill -KILL $PPID'
! run > /dev/null 2>&1 || fail "a deploy that was killed reported success"
stub systemctl
[[ $(cat "$app/railradius.jar") == 'broken jar' ]] || fail "killed too early to test it"
upload railradius.jar 'broken jar'
stub curl '! grep -q broken "'"$app"'/railradius.jar"'
! run > /dev/null 2>&1 || fail "a broken jar reported as healthy"
stub curl '[[ ! -f "'"$dir"'/unhealthy" ]]'
[[ $(cat "$app/railradius.jar") == 'jar A' ]] || fail "the good jar was lost: $(cat "$app/railradius.jar")"

# An undo turns the refresh's own deploys off, or the next run would bring the same data back
mkdir -p "$root/etc/railradius-refresh"
touch "$root/etc/railradius-refresh/auto-deploy"
upload gtfs-store.bin 'bad store'
run > /dev/null
run rollback-data > /dev/null
[[ ! -e "$root/etc/railradius-refresh/auto-deploy" ]] || fail "the refresh still deploys by itself after an undo"

# Undoing a release takes the newer code's weekly stores along, which the older code may not read
upload railradius.jar 'jar 3' gtfs-store.bin 'store of jar 3'
run > /dev/null
upload gtfs-store.bin 'weekly store of jar 3'
run > /dev/null
run rollback > /dev/null
! run rollback-data > /dev/null 2>&1 || fail "the older code got a store of the newer one"
[[ $(store) == 'other store' ]] || fail "wrong store after undoing a release: $(store)"

# The wrong undo by hand after a power cut keeps the mark of what was cut off, so the next deploy still undoes that
# first
cut_off() { # cut_off <name> <content>: a deploy that is killed while the app starts
  upload "$1" "$2"
  stub systemctl '[[ $1 != restart ]] || kill -KILL $PPID'
  ! run > /dev/null 2>&1 || fail "a deploy that was killed reported success"
  stub systemctl
}
upload gtfs-store.bin 'good data'
run > /dev/null
good=$(cat "$app/railradius.jar")
cut_off railradius.jar 'broken jar'
run rollback-data > /dev/null
upload railradius.jar 'broken jar'
stub curl '! grep -q broken "'"$app"'/railradius.jar"'
! run > /dev/null 2>&1 || fail "a broken jar reported as healthy"
stub curl '[[ ! -f "'"$dir"'/unhealthy" ]]'
[[ $(cat "$app/railradius.jar") == "$good" ]] || fail "rollback-data lost the good jar: $(cat "$app/railradius.jar")"
upload railradius.jar 'jar E'
run > /dev/null
cut_off gtfs-store.bin 'broken data'
run rollback > /dev/null
upload railradius.jar 'jar F'
run > /dev/null
[[ $(store) != 'broken data' ]] || fail "rollback dropped the mark of the cut off data deploy"

echo "deploy-swap-cut-off: all checks passed"

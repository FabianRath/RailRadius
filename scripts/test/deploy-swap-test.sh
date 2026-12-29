#!/usr/bin/env bash
# Checks scripts/deploy-swap.sh (#182) in a fake root with stand-ins for systemctl, curl and the owner changes: a
# deploy puts jar, engine library, data and frontend in place and keeps the old ones as .prev, a refused upload changes nothing, an
# unhealthy start rolls back by itself, and rollback undoes the last deploy. The link checks run only where ln -s makes
# real links (Linux; Git Bash on Windows copies instead).
# Usage: scripts/test/deploy-swap-test.sh
source "$(dirname "$0")/lib.sh"
root=$dir/root
bin=$dir/bin
calls=$dir/calls
app=$root/opt/railradius
incoming=$root/var/lib/railradius-deploy/incoming
mkdir -p "$bin" "$app/data" "$app/frontend" "$incoming"

stub systemctl
stub chown
stub curl '[[ ! -f "'"$dir"'/unhealthy" ]]'
# Data deploys name a folder by the second
stub_counting_date

# A start that never gets healthy is waited for: health_timeout=1 shortens that where no healthy one follows
run() {
  : > "$calls"
  PATH="$bin:$PATH" DEPLOY_ROOT=$root DEPLOY_HEALTH_TIMEOUT=${health_timeout:-2} DEPLOY_POLL_SECONDS=0.1 scripts/deploy-swap.sh "$@"
}
called() { grep -qx -- "$1" "$calls"; }
sums() { (cd "$incoming" && sha256sum -- $(ls | grep -vx SHA256SUMS) > SHA256SUMS); }
upload() { # upload <name> <content>...
  while (( $# )); do printf '%s' "$2" > "$incoming/$1"; shift 2; done
  sums
}
frontend_tar() { # frontend_tar <index.html content>
  mkdir -p "$dir/fe/js"; printf '%s' "$1" > "$dir/fe/index.html"; echo 'x' > "$dir/fe/js/main.js"
  # Dated long before what is served, like files of an older checkout
  touch -d 2020-01-01 "$dir/fe/index.html" "$dir/fe/js/main.js"
  tar -cf "$incoming/frontend.tar" -C "$dir/fe" .
}
page_newer_than_mark() {
  [[ "$app/frontend/index.html" -nt "$dir/mark" && "$app/frontend/js/main.js" -nt "$dir/mark" ]]
}

echo 'old jar' > "$app/railradius.jar"
echo 'old store' > "$app/data/gtfs-store.bin"
echo 'old page' > "$app/frontend/index.html"

# A deploy of all three kinds
touch "$dir/mark"
frontend_tar 'new page'
upload railradius.jar 'new jar' librailradius_engine.so 'new engine' gtfs-store.bin 'new store' \
  gtfs-store.bin.build.json '{}'
out=$(run)
[[ $(cat "$app/railradius.jar") == 'new jar' ]] || fail "jar not installed"
[[ $(cat "$app/librailradius_engine.so") == 'new engine' ]] || fail "engine library not installed next to the jar"
[[ $(cat "$app/railradius.jar.prev") == 'old jar' ]] || fail "old jar not kept as .prev"
[[ $(cat "$app/data/gtfs-store.bin") == 'new store' ]] || fail "store not installed"
[[ -f "$app/data/gtfs-store.bin.build.json" ]] || fail "build info not installed"
[[ $(cat "$app/frontend/index.html") == 'new page' && -f "$app/frontend/js/main.js" ]] || fail "frontend not unpacked"
page_newer_than_mark || fail "installed page keeps its upload's dates, so browsers may keep the old one"
[[ $(cat "$app/frontend.prev/index.html") == 'old page' ]] || fail "old frontend not kept as .prev"
# Served, not written by the app: root's (GHSA-x7ww-3jj4-m2gh)
called "chown -R root:root $root/var/lib/railradius-deploy/stage/frontend.new" || fail "frontend not root's"
[[ -z "$(ls -A "$incoming")" ]] || fail "incoming not emptied"
[[ ! -e "$root/var/lib/railradius-deploy/stage" ]] || fail "stage left behind"
called "systemctl restart railradius" || fail "service not restarted"
grep -q healthy <<< "$out" || fail "no health report"

# Refused uploads change nothing and restart nothing
refused() { # refused <reason>
  ! run > /dev/null 2>&1 || fail "accepted an upload with $1"
  [[ $(cat "$app/railradius.jar") == 'new jar' ]] || fail "changed the jar despite $1"
  ! called "systemctl restart railradius" || fail "restarted despite $1"
  rm -f "$incoming"/*
}
upload railradius.jar 'evil'; sed -i 's/^[0-9a-f]*/0000/' "$incoming/SHA256SUMS"; refused "a wrong checksum"
upload railradius.jar 'jar' other.txt 'x'; refused "an unknown name"
upload railradius.jar 'jar'; rm "$incoming/SHA256SUMS"; refused "no SHA256SUMS"
upload railradius.jar 'jar'; echo 'unlisted' > "$incoming/rail-tracks.bin"; refused "a file missing from SHA256SUMS"
upload SHA256SUMS ''; : > "$incoming/SHA256SUMS"; refused "nothing to deploy"
ln -s /etc/hostname "$dir/link" 2> /dev/null || true
if [[ -L "$dir/link" ]]; then
  ln -s /etc/hostname "$incoming/railradius.jar"; (cd "$incoming" && sha256sum railradius.jar > SHA256SUMS)
  refused "a link as the jar"
  mkdir -p "$dir/fe2"; ln -s /etc "$dir/fe2/etc"; tar -cf "$incoming/frontend.tar" -C "$dir/fe2" .; sums
  refused "a link in the frontend"
else
  echo "deploy-swap: link checks skipped (ln -s makes no links here)"
fi

# An unhealthy start puts the old files back
upload railradius.jar 'broken jar'
touch "$dir/unhealthy"
! health_timeout=1 run > /dev/null 2>&1 || fail "reported success although never healthy"
rm "$dir/unhealthy"
[[ $(cat "$app/railradius.jar") == 'new jar' ]] || fail "broken jar not rolled back"
[[ $(cat "$app/data/gtfs-store.bin") == 'new store' ]] || fail "store touched by a jar-only deploy"

# Rollback by hand undoes the last deploy only
upload railradius.jar 'newer jar' rail-tracks.bin 'tracks'
run > /dev/null
run rollback > /dev/null
[[ $(cat "$app/railradius.jar") == 'new jar' ]] || fail "rollback did not restore the jar"
[[ ! -e "$app/data/rail-tracks.bin" ]] || fail "rollback kept a file that did not exist before"
! run rollback > /dev/null 2>&1 || fail "a second rollback found something to undo"

# Browsers that hold the newer page must be sent the restored one
frontend_tar 'newer page'; sums
run > /dev/null
touch "$dir/mark"
run rollback > /dev/null
[[ $(cat "$app/frontend/index.html") == 'new page' ]] || fail "rollback did not restore the frontend"
page_newer_than_mark || fail "restored page keeps its old dates, so browsers keep the newer one"

# A rollback that stops while it dates the page has taken nothing away yet, so it can be run again
frontend_tar 'newest page'; sums
run > /dev/null
stub touch 'exit 1'
! run rollback > /dev/null 2>&1 || fail "reported success although the page could not be dated"
[[ $(cat "$app/frontend/index.html") == 'newest page' ]] || fail "changed the page without dating it"
rm "$bin/touch"
run rollback > /dev/null
[[ $(cat "$app/frontend/index.html") == 'new page' ]] || fail "a repeated rollback did not restore the frontend"

# stops_at <command> <n>: that command fails from its nth call on, as when the disk is full or the process killed
stops_at() {
    printf '#!/bin/bash\necho x >> "%s/count"\n(( $(wc -l < "%s/count") < %s )) || exit 1\nexec %s "$@"\n' \
        "$dir" "$dir" "$2" "$(PATH=${PATH#"$bin":} command -v "$1")" > "$bin/$1"
    chmod +x "$bin/$1"
    rm -f "$dir/count"
}
# One cut off between two files goes on where it stopped, and a lost connection, where no message gets out, stops none
frontend_tar 'newest page'
upload railradius.jar 'newest jar'
run > /dev/null
stops_at mv 2
! run rollback > /dev/null 2>&1 || fail "the rollback was not cut off"
rm "$bin/mv"
run rollback > /dev/null
[[ $(cat "$app/frontend/index.html") == 'new page' && $(cat "$app/railradius.jar") == 'new jar' ]] \
    || fail "a rollback run again did not restore both"
frontend_tar 'newest page'
upload railradius.jar 'newest jar'
run > /dev/full 2>&1 || fail "a lost connection stopped the deploy"
run rollback > /dev/full 2>&1 || fail "a lost connection stopped the rollback"
[[ $(cat "$app/frontend/index.html") == 'new page' && $(cat "$app/railradius.jar") == 'new jar' ]] \
    || fail "a rollback over a lost connection did not restore both"
! run something > /dev/null 2>&1 || fail "accepted an unknown argument"

# Data deployed alone has its own way back, three steps deep, and leaves the code release's untouched
store() { cat "$app/data/gtfs-store.bin"; }
data_deploy() { upload gtfs-store.bin "$1" moved-stations.tsv "ids $1"; run > /dev/null; }
upload railradius.jar 'release jar'
run > /dev/null
for week in 1 2 3 4; do data_deploy "store $week"; done
[[ $(store) == 'store 4' && $(cat "$app/data/moved-stations.tsv") == 'ids store 4' ]] || fail "data not installed"
[[ $(ls "$root/var/lib/railradius-deploy/data-releases" | wc -l) == 3 ]] || fail "not three data releases kept"
upload gtfs-store.bin 'broken store'
touch "$dir/unhealthy"
! health_timeout=1 run > /dev/null 2>&1 || fail "reported success with a store that never got healthy"
rm "$dir/unhealthy"
[[ $(store) == 'store 4' ]] || fail "broken store not rolled back"
run rollback-data > /dev/null
[[ $(store) == 'store 3' && $(cat "$app/data/moved-stations.tsv") == 'ids store 3' ]] || fail "data not rolled back"
run rollback-data > /dev/null
[[ $(store) == 'store 2' ]] || fail "data not rolled back a second time"
[[ $(cat "$app/railradius.jar") == 'release jar' ]] || fail "data rollback touched the jar"
run rollback > /dev/null
[[ $(cat "$app/railradius.jar") == 'new jar' && $(store) == 'store 2' ]] || fail "code rollback lost to data deploys"

# New code with its own store: the stores from before may have a format it can't read
upload railradius.jar 'jar 2' gtfs-store.bin 'store of jar 2'
run > /dev/null
! run rollback-data > /dev/null 2>&1 || fail "data rolled back to before a release that brought its own"
run rollback > /dev/null
[[ $(cat "$app/railradius.jar") == 'new jar' && $(store) == 'store 2' ]] || fail "jar and store not rolled back together"

# The data refresh's store: only a store, only a new one, and only one the served jar's own build wrote
out=$root/var/lib/railradius-refresh/outgoing
refreshed() { # refreshed <store> [other name]: what scripts/data-refresh.sh leaves
    rm -rf "$out"; mkdir -p "$out"
    echo "$1" > "$out/gtfs-store.bin"; echo '{}' > "$out/gtfs-store.bin.build.json"; echo "ids $1" > "$out/moved-stations.tsv"
    [[ -z "${2:-}" ]] || echo planted > "$out/$2"
    (cd "$out" && sha256sum -- * > "$dir/sums" && mv "$dir/sums" SHA256SUMS)
}
refused() { ! run refresh > "$dir/refused" 2>&1 && grep -q "$1" "$dir/refused"; }
touch -d '1 minute ago' "$app/railradius.jar" "$app/data/gtfs-store.bin"
refreshed 'weekly store'
run refresh > /dev/null
[[ $(store) == 'weekly store' && $(cat "$app/data/moved-stations.tsv") == 'ids weekly store' ]] || fail "refresh not installed"
refused "served already" || fail "installed the same store again"
run rollback-data > /dev/null
[[ $(store) == 'store 2' ]] || fail "refresh not rolled back"
for name in railradius.jar frontend.tar rail-tiles.pmtiles; do
    refreshed 'weekly store' "$name"
    refused "does not come from the data refresh" || fail "the refresh could install $name"
done
refreshed 'weekly store'
echo changed > "$out/gtfs-store.bin"
refused "checksums do not match" || fail "installed a damaged refresh"
refreshed 'weekly store'
touch -d '1 minute ago' "$out/gtfs-store.bin"
touch "$app/railradius.jar"
refused "older than the jar" || fail "installed a store from before the jar"
refreshed 'weekly store'
touch -d '1 hour ago' "$app/railradius.jar"
touch -d '1 minute ago' "$out/gtfs-store.bin"
touch "$app/data/gtfs-store.bin"
refused "served store is newer" || fail "installed an older store over a newer one"
refreshed 'weekly store'
rm "$out/SHA256SUMS"
refused "no SHA256SUMS" || fail "installed without checksums"
rm -rf "$out"
refused "nothing to deploy" || fail "no message without a refreshed store"
[[ $(store) == 'store 2' ]] || fail "a refused refresh changed the store"

# Two deploys at once, and the lock of one that was cut off, also when another program has its number by now
lock=$root/var/lib/railradius-deploy/lock
mkdir "$lock"
bash -c 'sleep 20; :' deploy-swap > /dev/null 2>&1 & holder=$!
echo $holder > "$lock/pid"
upload gtfs-store.bin 'other store'
! run > /dev/null 2>&1 || fail "two deploys at once"
kill $holder
mkdir -p "$lock"
sleep 20 > /dev/null 2>&1 & holder=$!
echo $holder > "$lock/pid"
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

echo "deploy-swap: all checks passed"

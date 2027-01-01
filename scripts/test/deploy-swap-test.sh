#!/usr/bin/env bash
# Checks scripts/deploy-swap.sh (#182): a deploy puts jar, engine library, data and frontend in place and keeps the old
# ones as .prev, a refused upload changes nothing, an unhealthy start rolls back by itself, rollback and rollback-data
# undo a deploy, and refresh takes only the data refresh's own store. What happens when it is cut off, runs twice or is
# killed: deploy-swap-cut-off-test.sh. The link checks run only where ln -s makes real links (Linux; Git Bash on Windows
# copies instead).
# Usage: scripts/test/deploy-swap-test.sh
source "$(dirname "$0")/deploy-swap-setup.sh"
called() { grep -qx -- "$1" "$calls"; }
page_newer_than_mark() {
  [[ "$app/frontend/index.html" -nt "$dir/mark" && "$app/frontend/js/main.js" -nt "$dir/mark" ]]
}

# A deploy of all three kinds
touch "$dir/mark"
frontend_tar 'new page'
# The server sends a file's .br in its place (#476): one left from the page before would send that page
echo 'old page in Brotli' > "$app/frontend/index.html.br"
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
[[ ! -e "$app/frontend/index.html.br" ]] || fail "a .br from before outlived the deploy of a page without it"
[[ -f "$app/frontend.prev/index.html.br" ]] || fail "the old page's .br did not stay with its file"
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
upload railradius.jar 'newer jar' rail-tracks.bin 'tracks' graph-layout.tsv.gz 'layout'
run > /dev/null
[[ $(cat "$app/data/graph-layout.tsv.gz") == 'layout' ]] || fail "network layout not installed"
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
    echo "updates $1" > "$out/timetable-updates.zip"
    [[ -z "${2:-}" ]] || echo planted > "$out/$2"
    (cd "$out" && sha256sum -- * > "$dir/sums" && mv "$dir/sums" SHA256SUMS)
}
refused() { ! run refresh > "$dir/refused" 2>&1 && grep -q "$1" "$dir/refused"; }
touch -d '1 minute ago' "$app/railradius.jar" "$app/data/gtfs-store.bin"
refreshed 'weekly store'
run refresh > /dev/null
[[ $(store) == 'weekly store' && $(cat "$app/data/moved-stations.tsv") == 'ids weekly store' ]] || fail "refresh not installed"
updates() { cat "$app/data/timetable-updates.zip"; }
[[ $(updates) == 'updates weekly store' ]] || fail "timetable updates not installed with their store"
refused "served already" || fail "installed the same store again"
run rollback-data > /dev/null
[[ $(store) == 'store 2' && ! -e "$app/data/timetable-updates.zip" ]] || fail "refresh not rolled back"
# A refresh that could not make updates brings the store alone
refreshed 'store without updates'; rm "$out/timetable-updates.zip"; (cd "$out" && sha256sum gtfs-store.bin* moved* > SHA256SUMS)
run refresh > /dev/null || fail "a store without timetable updates not installed"
[[ $(store) == 'store without updates' ]] || fail "store without timetable updates not installed"
run rollback-data > /dev/null
[[ $(store) == 'store 2' ]] || fail "store without timetable updates not rolled back"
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

# A deploy that fails before its first file is in place keeps the way back of the deploy before
upload railradius.jar 'good jar'; run > /dev/null
frontend_tar 'never installed'; sums
stops_at tar 2
! run > /dev/null 2>&1 || fail "reported success although the page could not be unpacked"
rm "$bin/tar"
run rollback > /dev/null || fail "a failed deploy wiped the way back"
[[ $(cat "$app/railradius.jar") != 'good jar' ]] || fail "rollback did not undo the good deploy"

# The base map (#482): moved, with its checksum and build info, and one old copy of it whatever way it came
base_deploy() {
  upload base-tiles.pmtiles "$1" base-tiles.pmtiles.sha256 "sum of $1" base-tiles.pmtiles.build.json "{$1}"
  run > /dev/null
}
base() { cat "$app/data/base-tiles.pmtiles"; }
old_copies() { find "$app/data" "$root/var/lib/railradius-deploy/data-releases" -name 'base-tiles.pmtiles' -o \
  -name 'base-tiles.pmtiles.prev' | grep -v "^$app/data/base-tiles.pmtiles$" | wc -l; }
echo 'half' > "$incoming/base-tiles.pmtiles.0123.part"
base_deploy 'world 1'
[[ $(base) == 'world 1' && $(cat "$app/data/base-tiles.pmtiles.sha256") == 'sum of world 1' ]] || fail "base map not installed"
[[ -f "$incoming/base-tiles.pmtiles.0123.part" ]] || fail "a deploy removed a partial upload"
base_deploy 'world 2'
upload railradius.jar 'jar 3' base-tiles.pmtiles 'world 3'
run > /dev/null
[[ $(base) == 'world 3' && $(old_copies) == 1 ]] || fail "not one old copy after a code deploy: $(old_copies)"
run rollback > /dev/null
[[ $(base) == 'world 2' ]] || fail "base map not rolled back with the code"
base_deploy 'world 4'
base_deploy 'world 5'
[[ $(old_copies) == 1 ]] || fail "more than one old copy of the base map: $(old_copies)"
run rollback-data > /dev/null
[[ $(base) == 'world 4' && $(cat "$app/data/base-tiles.pmtiles.sha256") == 'sum of world 4' ]] \
  || fail "base map not rolled back"
run rollback-data > /dev/null
[[ $(base) == 'world 4' ]] || fail "a rollback without an older copy changed the base map"
# A second name of another file is not moved, which would hand that file's permissions to the app
echo 'other file' > "$dir/other"
rm -f "$incoming"/*
ln "$dir/other" "$incoming/base-tiles.pmtiles"
(cd "$incoming" && sha256sum base-tiles.pmtiles > SHA256SUMS)
! run > /dev/null 2>&1 || fail "installed a second name of another file"
[[ $(base) == 'world 4' ]] || fail "the refused base map was installed"
rm -f "$incoming"/*

echo "deploy-swap: all checks passed"

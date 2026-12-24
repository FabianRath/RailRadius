#!/usr/bin/env bash
# Checks scripts/deploy-swap.sh (#182) in a fake root with stand-ins for systemctl, curl and the owner changes: a
# deploy puts jar, engine library, data and frontend in place and keeps the old ones as .prev, a refused upload changes nothing, an
# unhealthy start rolls back by itself, and rollback undoes the last deploy. The link checks run only where ln -s makes
# real links (Linux; Git Bash on Windows copies instead).
# Usage: scripts/test/deploy-swap-test.sh
set -euo pipefail
cd "$(dirname "$0")/../.."
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
root=$dir/root
bin=$dir/bin
calls=$dir/calls
app=$root/opt/railradius
incoming=$root/var/lib/railradius-deploy/incoming
mkdir -p "$bin" "$app/data" "$app/frontend" "$incoming"

stub() {
  printf '#!/usr/bin/env bash\necho "%s $*" >> "%s"\n%s\n' "$1" "$calls" "${2:-}" > "$bin/$1"
  chmod +x "$bin/$1"
}
stub systemctl
stub chown
stub curl '[[ ! -f "'"$dir"'/unhealthy" ]]'
# install without -o/-g: the test does not run as root
real_install=$(command -v install)
cat > "$bin/install" <<EOF
#!/usr/bin/env bash
args=()
while (( \$# )); do case "\$1" in -o|-g) shift 2 ;; *) args+=("\$1"); shift ;; esac; done
exec "$real_install" "\${args[@]}"
EOF
chmod +x "$bin/install"

run() {
  : > "$calls"
  PATH="$bin:$PATH" DEPLOY_ROOT=$root DEPLOY_HEALTH_TIMEOUT=2 DEPLOY_POLL_SECONDS=1 scripts/deploy-swap.sh "$@"
}
fail() { echo "FAIL: $1" >&2; exit 1; }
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
called "chown -R root:root $root/var/lib/railradius-deploy/stage/frontend.tar.new" || fail "frontend not root's"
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
! run > /dev/null 2>&1 || fail "reported success although never healthy"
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

# One cut off between two files (its first message fails here, as over a lost connection) goes on where it stopped
frontend_tar 'newest page'
upload railradius.jar 'newest jar'
run > /dev/null
! run rollback > /dev/full 2>&1 || fail "the rollback was not cut off"
[[ $(cat "$app/railradius.jar") == 'newest jar' ]] || fail "the rollback was cut off too late to test it"
run rollback > /dev/null
[[ $(cat "$app/frontend/index.html") == 'new page' ]] || fail "a rollback run again removed the restored page"
[[ $(cat "$app/railradius.jar") == 'new jar' ]] || fail "a rollback run again did not restore the jar"
! run something > /dev/null 2>&1 || fail "accepted an unknown argument"

# Data deployed alone has its own way back, three steps deep, and leaves the code release's untouched
store() { cat "$app/data/gtfs-store.bin"; }
data_deploy() { upload gtfs-store.bin "$1" moved-stations.tsv "ids $1"; run > /dev/null; sleep 1; }
upload railradius.jar 'release jar'
run > /dev/null
for week in 1 2 3 4; do data_deploy "store $week"; done
[[ $(store) == 'store 4' && $(cat "$app/data/moved-stations.tsv") == 'ids store 4' ]] || fail "data not installed"
[[ $(ls "$root/var/lib/railradius-deploy/data-releases" | wc -l) == 3 ]] || fail "not three data releases kept"
upload gtfs-store.bin 'broken store'
touch "$dir/unhealthy"
! run > /dev/null 2>&1 || fail "reported success with a store that never got healthy"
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
sleep 1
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
rm -rf "$out"
refused "nothing to deploy" || fail "no message without a refreshed store"
[[ $(store) == 'store 2' ]] || fail "a refused refresh changed the store"

# Two deploys at once, and the lock of one that was cut off
mkdir "$root/var/lib/railradius-deploy/lock"
echo $$ > "$root/var/lib/railradius-deploy/lock/pid"
upload gtfs-store.bin 'other store'
! run > /dev/null 2>&1 || fail "two deploys at once"
echo 999999 > "$root/var/lib/railradius-deploy/lock/pid"
run > /dev/null
[[ $(store) == 'other store' && ! -e "$root/var/lib/railradius-deploy/lock" ]] || fail "blocked by an old lock"

echo "deploy-swap: all checks passed"

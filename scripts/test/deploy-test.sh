#!/usr/bin/env bash
# Checks scripts/deploy.sh (#182) in a copy of the repo's layout with stand-ins for mvn, ssh and scp: each kind uploads
# the right files with a matching SHA256SUMS and then runs the swap script, rail tiles or a track network of the dev
# area are refused, code is deployed only from a clean origin/main, and a failed build uploads nothing. The server side is scripts/test/deploy-swap-test.sh.
# Usage: scripts/test/deploy-test.sh
set -euo pipefail
cd "$(dirname "$0")/../.."
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
repo=$dir/repo
bin=$dir/bin
calls=$dir/calls
server=$dir/server
mkdir -p "$repo/scripts" "$repo/backend/data" "$repo/frontend/js" "$repo/frontend/test" "$bin" "$server"
cp scripts/deploy.sh "$repo/scripts/"

stub() {
  printf '#!/usr/bin/env bash\necho "%s $*" >> "%s"\n%s\n' "$1" "$calls" "${2:-}" > "$bin/$1"
  chmod +x "$bin/$1"
}
# mvn builds the jar and the engine; MVN_FAIL makes the build fail
stub mvn '[[ -z "${MVN_FAIL:-}" ]] || exit 1
mkdir -p backend/target frontend/engine; echo jar > backend/target/railradius-backend-0.0.1-SNAPSHOT.jar
echo wasm > frontend/engine/search.wasm'
stub ssh
# scp copies into the fake server's incoming/
stub scp 'args=("$@"); n=${#args[@]}; cp "${args[@]:1:n-2}" "'"$server"'/"'

data_set() { # data_set <tiles input> <tracks input> [<station names input>]
  for f in gtfs-store.bin rail-tracks.bin rail-tiles.pmtiles station-names.json; do
    echo "$f" > "$repo/backend/data/$f"
  done
  echo "{\"inputs\": [\"$1\"]}" > "$repo/backend/data/rail-tiles.pmtiles.build.json"
  echo "{\"inputs\": [\"$2\"]}" > "$repo/backend/data/rail-tracks.bin.build.json"
  echo "{\"inputs\": [\"${3:-europe.names.osm.pbf}\"]}" > "$repo/backend/data/station-names.json.build.json"
}
echo page > "$repo/frontend/index.html"
echo main > "$repo/frontend/js/main.js"
echo test > "$repo/frontend/test/a.test.js"
echo stray > "$repo/frontend/untracked.txt"
(cd "$repo" && git init -q && git config core.autocrlf false \
  && git add frontend/index.html frontend/js frontend/test scripts \
  && git -c user.name=t -c user.email=t@t commit -qm init && git branch -qM main   && git init -q --bare "$dir/origin.git" && git remote add origin "$dir/origin.git" && git push -q origin main)

run() {
  : > "$calls"; rm -f "$server"/*
  (cd "$repo" && PATH="$bin:$PATH" scripts/deploy.sh "$@")
}
fail() { echo "FAIL: $1" >&2; exit 1; }
uploaded() { (cd "$server" && ls | tr '\n' ' '); }
sums_match() { (cd "$server" && sha256sum --quiet -c SHA256SUMS) || fail "SHA256SUMS does not match the upload"; }
swapped() { grep -qx 'ssh railradius sudo -n /usr/local/sbin/railradius-deploy-swap' "$calls"; }

run jar > /dev/null
[[ $(uploaded) == "SHA256SUMS railradius.jar " ]] || fail "jar deploy uploaded: $(uploaded)"
sums_match
grep -qx 'mvn -q -f backend/pom.xml clean package' "$calls" || fail "jar not built with its tests"
swapped || fail "swap script not run after the jar upload"

run frontend > /dev/null
[[ $(uploaded) == "SHA256SUMS frontend.tar " ]] || fail "frontend deploy uploaded: $(uploaded)"
sums_match
listing=$(tar -tf "$server/frontend.tar" | sed 's|^\./||' | sort | tr '\n' ' ')
[[ "$listing" == *"index.html"* && "$listing" == *"js/main.js"* && "$listing" == *"engine/search.wasm"* ]] \
  || fail "frontend.tar lacks page, script or engine: $listing"
[[ "$listing" != *"untracked.txt"* && "$listing" != *"a.test.js"* ]] || fail "frontend.tar has untracked or test files"
grep -q 'mvn -q -f browser-engine/pom.xml verify' "$calls" || fail "browser engine not built"

data_set europe.rail.osm.pbf europe.rail.osm.pbf
run data > /dev/null
expected="SHA256SUMS gtfs-store.bin rail-tiles.pmtiles rail-tiles.pmtiles.build.json"
expected="$expected rail-tracks.bin rail-tracks.bin.build.json station-names.json station-names.json.build.json "
[[ $(uploaded) == "$expected" ]] || fail "data deploy uploaded: $(uploaded)"
sums_match
! grep -q mvn "$calls" || fail "a data deploy built code"
data_set planet.rail.osm.pbf europe.rail.osm.pbf
run data > /dev/null || fail "refused the world's rail tiles"

data_set austria.rail.osm.pbf europe.rail.osm.pbf
! run data > /dev/null 2>&1 || fail "deployed rail tiles of the dev area"
data_set europe.rail.osm.pbf austria.rail.osm.pbf
! run data > /dev/null 2>&1 || fail "deployed a track network of the dev area"
data_set europe.rail.osm.pbf europe.rail.osm.pbf austria.names.osm.pbf
! run data > /dev/null 2>&1 || fail "deployed station names of the dev area"
rm "$repo/backend/data/rail-tracks.bin.build.json"
! run data > /dev/null 2>&1 || fail "deployed a track network without build info"
[[ -z "$(uploaded)" ]] && ! swapped || fail "a refused data set reached the server"

(cd "$repo" && git -c user.name=t -c user.email=t@t commit -q --allow-empty -m unreleased)
! run jar > /dev/null 2>&1 || fail "deployed code that is not on origin/main"
data_set europe.rail.osm.pbf europe.rail.osm.pbf
run data > /dev/null || fail "refused data while the code is not on origin/main"
(cd "$repo" && git reset -q --hard origin/main)
echo changed >> "$repo/frontend/index.html"
! run frontend > /dev/null 2>&1 || fail "deployed uncommitted code"
(cd "$repo" && git checkout -q frontend/index.html)
[[ -z "$(uploaded)" ]] || fail "refused code reached the server"

! MVN_FAIL=1 run jar > /dev/null 2>&1 || fail "went on after the build failed"
[[ -z "$(uploaded)" ]] && ! swapped || fail "a failed build reached the server"
! run nonsense > /dev/null 2>&1 || fail "accepted an unknown kind"
! run > /dev/null 2>&1 || fail "ran without saying what to deploy"

echo "deploy: all checks passed"

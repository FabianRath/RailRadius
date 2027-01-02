#!/usr/bin/env bash
# Checks scripts/deploy.sh (#182) in a copy of the repo's layout with stand-ins for mvn, ssh and scp: each kind uploads
# the right files with a matching SHA256SUMS and then runs the swap script, rail tiles or a track network of the dev
# area are refused, code is deployed only from a clean origin/main, a failed build uploads nothing, and status tells
# which data files differ from the server's without deploying. The server side: deploy-swap-*test.sh.
# Usage: scripts/test/deploy-test.sh
source "$(dirname "$0")/lib.sh"
repo=$dir/repo
bin=$dir/bin
calls=$dir/calls
server=$dir/server
served=$dir/served
fs=$dir/fs
mkdir -p "$repo/scripts" "$repo/backend/data" "$repo/frontend/js" "$repo/frontend/test" "$repo/frontend/vendor" "$bin" "$server" "$served"
cp scripts/deploy.sh scripts/brotli.mjs "$repo/scripts/"

# mvn builds the jar; MVN_FAIL makes the build fail
stub mvn '[[ -z "${MVN_FAIL:-}" ]] || exit 1
mkdir -p backend/target; echo jar > backend/target/railradius-backend-0.0.1-SNAPSHOT.jar'
# scripts/engine.sh builds the browser engine
stub "$repo/scripts/engine.sh" 'mkdir -p frontend/engine; echo wasm > frontend/engine/search.wasm'
# gh finds a commit's tests run, whose number here is the commit's, and downloads its engine library. GH_PASSED: the
# commits whose run passed, if not all
stub gh 'if [[ "$1 $2" == "run list" && "${GH_PASSED-$6}" == *"$6"* ]]; then echo "$6"; fi
if [[ "$1 $2" == "run download" ]]; then echo so > "${@: -1}/librailradius_engine.so"; fi'
# ssh runs the status script on the fake server's data folder in place of /opt/railradius/data, and finds the server's
# other files under fs/. Other commands run on the fake server's folders, with no swap script (SWAP_FAIL: it refuses)
stub ssh 'if [[ ${2:-} == "bash -s -- "* ]]; then
  set -- $2; shift 4; bash -s -- "'"$served"'" "${@/#\//'"$fs"'/}" | sed "s|^'"$fs"'||"
else
  cmd=${2//\/var\/lib\/railradius-deploy\/incoming/'"$server"'}
  cmd=${cmd//\/opt\/railradius\/data/'"$served"'}
  bash -c "${cmd//sudo -n \/usr\/local\/sbin\/railradius-deploy-swap/test -z \"${SWAP_FAIL:-}\"}"
fi'
# sftp adds to the remote file what the local one has beyond it, as "put -a" does; SFTP_BREAK: only that many bytes
stub sftp 'while read -r verb flag local remote; do
  [[ $verb == put ]] || continue
  remote=${remote/\/var\/lib\/railradius-deploy\/incoming/'"$server"'}
  have=$(stat -c %s "$remote")
  tail -c +$((have + 1)) "$local" | head -c "${SFTP_BREAK:-1000000}" >> "$remote"
  [[ -z "${SFTP_BREAK:-}" ]] || exit 1
done'
# scp copies into the fake server's incoming/
stub scp 'args=("$@"); n=${#args[@]}; cp "${args[@]:1:n-2}" "'"$server"'/"'

data_set() { # data_set <tiles input> <tracks input> [<station names input> [<untimed lines input>]]
  for f in gtfs-store.bin rail-tracks.bin rail-tiles.pmtiles untimed-lines.json station-names.json water-mask.bin \
    graph-layout.tsv.gz; do
    echo "$f" > "$repo/backend/data/$f"
  done
  echo "{\"inputs\": [\"$1\"]}" > "$repo/backend/data/rail-tiles.pmtiles.build.json"
  echo "{\"inputs\": [\"${4:-europe.rail.osm.pbf}\"]}" > "$repo/backend/data/untimed-lines.json.build.json"
  echo "{\"inputs\": [\"$2\"]}" > "$repo/backend/data/rail-tracks.bin.build.json"
  echo "{\"inputs\": [\"${3:-europe.names.osm.pbf}\"]}" > "$repo/backend/data/station-names.json.build.json"
}
echo page > "$repo/frontend/index.html"
echo main > "$repo/frontend/js/main.js"
echo letters > "$repo/frontend/vendor/letters.bin"
echo test > "$repo/frontend/test/a.test.js"
echo pom > "$repo/backend/pom.xml"
echo frontend/engine/ > "$repo/.gitignore"
(cd "$repo" && git init -q && git config core.autocrlf false \
  && git add .gitignore backend/pom.xml frontend/index.html frontend/js frontend/test frontend/vendor scripts \
  && git -c user.name=t -c user.email=t@t commit -qm init && git branch -qM main \
  && git init -q --bare "$dir/origin.git" && git remote add origin "$dir/origin.git" && git push -q origin main)

run() {
  : > "$calls"; [[ -n "${KEEP_UPLOAD:-}" ]] || rm -f "$server"/*
  (cd "$repo" && PATH="$bin:$PATH" scripts/deploy.sh "$@")
}
uploaded() { (cd "$server" && ls | tr '\n' ' '); }
sums_match() { (cd "$server" && sha256sum --quiet -c SHA256SUMS) || fail "SHA256SUMS does not match the upload"; }
swapped() { grep -q 'sudo -n /usr/local/sbin/railradius-deploy-swap' "$calls"; }

run jar > /dev/null
[[ $(uploaded) == "SHA256SUMS librailradius_engine.so railradius.jar " ]] || fail "jar deploy uploaded: $(uploaded)"
sums_match
grep -qx 'mvn -q -f backend/pom.xml clean package' "$calls" || fail "jar not built with its tests"
# The tests search with the engine's library, so it is built first
built=$(grep -nx 'engine.sh build' "$calls" | head -n 1 | cut -d: -f1)
packaged=$(grep -nx 'mvn -q -f backend/pom.xml clean package' "$calls" | cut -d: -f1)
[[ -n $built && $built -lt $packaged ]] || fail "engine not built before the jar's tests"
engine_from() { grep -qx "gh run download $1 --name engine-linux-x86_64 --dir .*" "$calls"; }
engine_from "$(git -C "$repo" rev-parse main)" || fail "engine library not taken from the released commit's tests"
swapped || fail "swap script not run after the jar upload"

if GH_PASSED="" run jar > /dev/null 2>&1; then fail "jar deployed without the engine library"; fi
[[ -z $(uploaded) ]] || fail "a jar deploy without engine library uploaded: $(uploaded)"

# A release of dev as it is takes the library from dev's tests, without waiting for main's own (#427)
repo_git() { git -C "$repo" -c user.name=t -c user.email=t@t "$@"; }
release_dev() { # release_dev <page of dev>: merges dev with that page into main, as a pull request does
  repo_git switch -q dev
  echo "$1" > "$repo/frontend/index.html"
  repo_git commit -qam "$1"
  repo_git switch -q main
  repo_git merge -q --no-ff -m release dev
  repo_git push -q origin main
  dev=$(git -C "$repo" rev-parse dev) main=$(git -C "$repo" rev-parse main)
}
repo_git branch dev
release_dev 'page 2'
GH_PASSED=$dev run jar > /dev/null || fail "waited for main's tests although dev's passed with the same files"
engine_from "$dev" && swapped || fail "engine library not taken from dev's tests"
GH_PASSED=$main run jar > /dev/null || fail "refused main's tests where dev's did not pass"
engine_from "$main" || fail "engine library not taken from main's tests"
# With a fix that only main has, dev's tests ran on other files
echo 'pom 2' > "$repo/backend/pom.xml"
repo_git commit -qam fix
release_dev 'page 3'
if GH_PASSED=$dev run jar > /dev/null 2>&1; then fail "took the engine library of dev's other files"; fi
[[ -z $(uploaded) ]] || fail "a jar deploy with dev's other files uploaded: $(uploaded)"
run jar > /dev/null
engine_from "$main" || fail "engine library not taken from main's tests although dev has other files"

# With a temp folder as Windows writes it, whose drive letter tar takes for a computer's name (#529)
TMPDIR=$(cygpath -m "$dir" 2> /dev/null || echo "$dir") run frontend > /dev/null
[[ $(uploaded) == "SHA256SUMS frontend.tar " ]] || fail "frontend deploy uploaded: $(uploaded)"
sums_match
listing=$(tar -tf "$server/frontend.tar" | sed 's|^\./||' | sort | tr '\n' ' ')
[[ "$listing" == *"index.html"* && "$listing" == *"js/main.js"* && "$listing" == *"engine/search.wasm"* ]] \
  || fail "frontend.tar lacks page, script or engine: $listing"
[[ "$listing" != *"untracked.txt"* && "$listing" != *"a.test.js"* ]] || fail "frontend.tar has untracked or test files"
grep -qx 'engine.sh build' "$calls" || fail "browser engine not built"
grep -qx 'engine.sh check' "$calls" || fail "browser engine not checked"
# Each .br is made from the file beside it in the upload (#476), and none stays in the repo
mkdir "$dir/unpacked"
tar -xf "$server/frontend.tar" -C "$dir/unpacked"
(cd "$dir/unpacked" && node -e '
  const fs = require("fs"), zlib = require("zlib");
  for (const file of ["index.html", "js/main.js", "vendor/letters.bin", "engine/search.wasm"]) {
    if (!zlib.brotliDecompressSync(fs.readFileSync(file + ".br")).equals(fs.readFileSync(file))) process.exit(1);
  }') || fail "the upload lacks a .br file, or one is not of the file beside it"
[[ -z $(find "$repo/frontend" -name '*.br') ]] || fail "a frontend deploy left .br files in frontend/"

data_set europe.rail.osm.pbf europe.rail.osm.pbf
run data > /dev/null
expected="SHA256SUMS graph-layout.tsv.gz rail-tiles.pmtiles rail-tiles.pmtiles.build.json"
expected="$expected rail-tracks.bin rail-tracks.bin.build.json station-names.json station-names.json.build.json "
expected="${expected}untimed-lines.json untimed-lines.json.build.json water-mask.bin "
[[ $(uploaded) == "$expected" ]] || fail "data deploy uploaded: $(uploaded)"
sums_match
! grep -qE '^(mvn|engine.sh) ' "$calls" || fail "a data deploy built code"
# The server builds a newer store every week, so the one here goes along only when it is named
run store > /dev/null
[[ $(uploaded) == "SHA256SUMS gtfs-store.bin " ]] || fail "store deploy uploaded: $(uploaded)"
# The table of old station IDs belongs to the store: it goes with it, and with nothing else
echo 'old:a	new:a' > "$repo/backend/data/moved-stations.tsv"
run store > /dev/null
[[ $(uploaded) == "SHA256SUMS gtfs-store.bin moved-stations.tsv " ]] || fail "store deploy left the table: $(uploaded)"
sums_match
run data > /dev/null
[[ $(uploaded) == "$expected" ]] || fail "data deploy without a store took its table along: $(uploaded)"
rm "$repo/backend/data/moved-stations.tsv"
grep -q "won't work" <<< "$(run store)" || fail "no word of a missing table of moved stations"
data_set planet.rail.osm.pbf europe.rail.osm.pbf
run data > /dev/null || fail "refused the world's rail tiles"

data_set austria.rail.osm.pbf europe.rail.osm.pbf
! run data > /dev/null 2>&1 || fail "deployed rail tiles of the dev area"
# The tiles' inputs name Planetiler's jar too, which is no planet
data_set 'planetiler-0.10.2.jar", "austria.rail.osm.pbf' europe.rail.osm.pbf
! run data > /dev/null 2>&1 || fail "deployed rail tiles of the dev area, taking Planetiler for the planet"
data_set europe.rail.osm.pbf austria.rail.osm.pbf
! run data > /dev/null 2>&1 || fail "deployed a track network of the dev area"
data_set europe.rail.osm.pbf europe.rail.osm.pbf austria.names.osm.pbf
! run data > /dev/null 2>&1 || fail "deployed station names of the dev area"
data_set europe.rail.osm.pbf europe.rail.osm.pbf europe.names.osm.pbf dev.rail.osm.pbf
! run data > /dev/null 2>&1 || fail "deployed the lines without timetable of the dev area"
data_set europe.rail.osm.pbf europe.rail.osm.pbf
rm "$repo/backend/data/rail-tracks.bin.build.json"
! run data > /dev/null 2>&1 || fail "deployed a track network without build info"
[[ -z "$(uploaded)" ]] && ! swapped || fail "a refused data set reached the server"

# The base map (#482): goes with data when it is here, resumed after a break, and only when the server's is another
base=$repo/backend/data/base-tiles.pmtiles
base_info() { echo "{\"inputs\": [\"$1\"]}" > "$base.build.json"; }
data_set europe.rail.osm.pbf europe.rail.osm.pbf
printf 'the whole world, to zoom 14' > "$base"
base_info planet.base.osm.pbf
! SFTP_BREAK=10 KEEP_UPLOAD=1 run data > /dev/null 2>&1 || fail "reported success although the upload broke off"
! swapped || fail "installed a half uploaded base map"
part=base-tiles.pmtiles.$(sha256sum < "$base" | cut -c1-16).part
[[ $(cat "$server/$part") == 'the whole ' ]] || fail "no partial upload kept: $(uploaded)"
KEEP_UPLOAD=1 run jar > /dev/null || fail "jar deploy beside a partial upload"
[[ -f "$server/$part" ]] || fail "another deploy removed the partial upload"
rm "$server"/[!b]* "$server"/SHA256SUMS 2> /dev/null || true
! SWAP_FAIL=1 KEEP_UPLOAD=1 run data > /dev/null 2>&1 || fail "reported success although the swap script refused"
[[ -f "$server/$part" && ! -e "$server/base-tiles.pmtiles" ]] || fail "a refused upload lost its name: $(uploaded)"
: > "$calls"
KEEP_UPLOAD=1 run data > /dev/null || fail "could not resume the upload"
! grep -q '^sftp' "$calls" || fail "uploaded a complete file again"
cmp -s "$server/base-tiles.pmtiles" "$base" || fail "the resumed upload is not the file"
[[ -f "$server/base-tiles.pmtiles.sha256" && -f "$server/base-tiles.pmtiles.build.json" ]] || fail "no sum: $(uploaded)"
sums_match
cp "$server"/base-tiles.pmtiles* "$served/"
run data > /dev/null || fail "data deploy with the server's base map"
[[ $(uploaded) == "$expected" ]] || fail "uploaded the base map the server has: $(uploaded)"
sums_match
printf 'a newer world' > "$base"
run data > /dev/null || fail "could not upload a new base map"
[[ $(cat "$server/base-tiles.pmtiles") == 'a newer world' ]] || fail "new base map not uploaded"
sums_match
base_info europe.base.osm.pbf
! run data > /dev/null 2>&1 || fail "deployed a base map that is not the planet's"
rm "$base.build.json"
! run data > /dev/null 2>&1 || fail "deployed a base map without build info"
rm "$base" "$base.sha256"
run data > /dev/null || fail "data deploy on a computer without the base map"
[[ $(uploaded) == "$expected" ]] || fail "data deploy without base map uploaded: $(uploaded)"
rm "$served"/base-tiles.pmtiles*

(cd "$repo" && git -c user.name=t -c user.email=t@t commit -q --allow-empty -m unreleased)
! run jar > /dev/null 2>&1 || fail "deployed code that is not on origin/main"
data_set europe.rail.osm.pbf europe.rail.osm.pbf
run data > /dev/null || fail "refused data while the code is not on origin/main"
(cd "$repo" && git reset -q --hard origin/main)
echo changed >> "$repo/frontend/index.html"
! run frontend > /dev/null 2>&1 || fail "deployed uncommitted code"
(cd "$repo" && git checkout -q frontend/index.html)
[[ -z "$(uploaded)" ]] || fail "refused code reached the server"
echo changed >> "$repo/backend/pom.xml"
! run jar > /dev/null 2>&1 || fail "deployed a jar built with an edited pom.xml"
(cd "$repo" && git checkout -q backend/pom.xml)
echo stray > "$repo/frontend/untracked.txt"
! run frontend > /dev/null 2>&1 || fail "deployed an untracked file"
rm "$repo/frontend/untracked.txt"

! MVN_FAIL=1 run jar > /dev/null 2>&1 || fail "went on after the build failed"
[[ -z "$(uploaded)" ]] && ! swapped || fail "a failed build reached the server"
! run nonsense > /dev/null 2>&1 || fail "accepted an unknown kind"
! run > /dev/null 2>&1 || fail "ran without saying what to deploy"

data_set europe.rail.osm.pbf europe.rail.osm.pbf
cp "$repo/backend/data/"* "$served/"
# The server's base map says its checksum in the file beside it; here it is worked out
echo 'world map' > "$served/base-tiles.pmtiles"
sha256sum < "$served/base-tiles.pmtiles" | cut -c1-64 > "$served/base-tiles.pmtiles.sha256"
echo 'world map' > "$repo/backend/data/base-tiles.pmtiles"
rm "$served/station-names.json" "$served/station-names.json.build.json"
data_set planet.rail.osm.pbf europe.rail.osm.pbf
echo planet > "$repo/backend/data/rail-tiles.pmtiles"
# What provision.sh installs; the server has an older refresh script and no crash mail
mkdir -p "$repo/deploy" "$repo/scripts/lib"
installed() { # installed <file here> <file on the server>
  echo "$1" > "$repo/$1"
  mkdir -p "$(dirname "$fs$2")"
  cp "$repo/$1" "$fs$2"
}
installed scripts/deploy-swap.sh /usr/local/sbin/railradius-deploy-swap
installed scripts/server-refresh.sh /usr/local/sbin/railradius-refresh
for f in data-refresh.sh send-mail.sh crash-mail.sh lib/work-lock.sh; do installed "scripts/$f" "/opt/railradius/$f"; done
for f in railradius-refresh.service railradius-refresh.timer; do installed "deploy/$f" "/etc/systemd/system/$f"; done
installed deploy/journald.conf /etc/systemd/journald.conf.d/railradius.conf
installed deploy/sshd.conf /etc/ssh/sshd_config.d/10-railradius.conf
echo old > "$fs/etc/systemd/journald.conf.d/railradius.conf"
echo old > "$fs/usr/local/sbin/railradius-refresh"
rm "$fs/opt/railradius/crash-mail.sh"
report=$(run status) || fail "status failed"
grep -qx 'deploy: gtfs-store.bin: same' <<< "$report" || fail "status: store not the same: $report"
[[ $report != *moved-stations.tsv* || $report == *'moved-stations.tsv: same'* ]] || fail "status: no table on either side: $report"
grep -qx 'deploy: base-tiles.pmtiles: same' <<< "$report" || fail "status: base map not the same: $report"
grep -qx 'deploy: rail-tracks.bin: same' <<< "$report" || fail "status: tracks not the same: $report"
grep -qx 'deploy: rail-tiles.pmtiles: DIFFERS' <<< "$report" || fail "status missed the tiles' build: $report"
grep -qx '  inputs only here: planet.rail.osm.pbf' <<< "$report" || fail "status missed the tiles' input: $report"
grep -qx '  inputs only on the server: europe.rail.osm.pbf' <<< "$report" || fail "status missed the server's input"
grep -qx '  server: missing' <<< "$report" || fail "status missed station names missing on the server: $report"
outdated=$(grep 'rerun provision.sh' <<< "$report" | cut -d' ' -f2 | tr '\n' ' ')
expected="/usr/local/sbin/railradius-refresh: /opt/railradius/crash-mail.sh: "
expected+="/etc/systemd/journald.conf.d/railradius.conf: "
[[ $outdated == "$expected" ]] \
  || fail "status: wrong server scripts named: $report"
[[ -z "$(uploaded)" ]] && ! swapped || fail "status deployed something"
# The data of another folder, as from a release worktree, whose own backend/data is empty
mv "$repo/backend/data" "$dir/data"
report=$(RAILRADIUS_DATA_DIR=$dir/data run status) || fail "status with another data folder failed"
grep -qx 'deploy: gtfs-store.bin: same' <<< "$report" || fail "status did not read the other data folder: $report"
RAILRADIUS_DATA_DIR=$dir/data run store > /dev/null || fail "store from another data folder"
[[ $(uploaded) == "SHA256SUMS gtfs-store.bin " ]] || fail "other data folder uploaded: $(uploaded)"
! run status data > /dev/null 2>&1 || fail "status deployed data too"

echo "deploy: all checks passed"

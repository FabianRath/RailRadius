#!/usr/bin/env bash
# Tests a store file against facts about the real railway (docs/known-trains.txt), in about 15 seconds; with the served
# store, in about a minute, also lists which stations are two now, which are one, and which like entries stand near.
# Usage: scripts/known-trains.sh [<store> [<served store>]] [<today yyyy-mm-dd>]
#   <store> defaults to backend/data/gtfs-store.bin. With the served store as second file only facts that the new one
#   broke fail. One of an older format can't be read: then every failed fact counts, and no station change is listed.
#   Exit code 1: don't deploy. JAR=<file> takes another build than backend/target's.
set -euo pipefail
cd "$(dirname "$0")/.."
native_path() { if command -v cygpath > /dev/null; then cygpath -m "$1"; else echo "$1"; fi; }
jar=${JAR:-$(ls backend/target/railradius-backend-*.jar)}
[[ $# -gt 0 ]] || set -- backend/data/gtfs-store.bin
files=()
for arg in "$@"; do [[ -f "$arg" ]] && files+=("$(native_path "$arg")") || files+=("$arg"); done
java -Xmx1500m -XX:+UseCompactObjectHeaders -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 \
  -cp "$(native_path "$jar")" -Dloader.main=com.railradius.service.KnownFactsCheck \
  org.springframework.boot.loader.launch.PropertiesLauncher docs/known-trains.txt "${files[@]}" \
  | { grep -vE '^[0-9:.]+ \[main\] INFO' || true; }

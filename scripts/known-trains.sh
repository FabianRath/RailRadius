#!/usr/bin/env bash
# Tests a store file against facts about the real railway (docs/known-trains.txt), in about 15 seconds; with the served
# store, in about a minute, also lists which stations are two now, which are one, and which like entries stand near.
# Usage: scripts/known-trains.sh [<store> [<served store>]] [<today yyyy-mm-dd>]
#   <store> defaults to backend/data/gtfs-store.bin. With the served store as second file only facts that the new one
#   broke fail. One of an older format can't be read: then every failed fact counts, and no station change is listed.
#   Exit code 1: don't deploy. The jar is backend/target's, packaged first when missing or older than a source;
#   JAR=<file> takes another build.
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/lib/backend-jar.sh
jar=${JAR:-$(backend_jar)}
# Without a store, also when only the day is given
[[ $# -gt 0 && ! "$1" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]] || set -- backend/data/gtfs-store.bin "$@"
files=()
for arg in "$@"; do [[ -f "$arg" ]] && files+=("$(native_path "$arg")") || files+=("$arg"); done
java_tool "$jar" KnownFactsCheck "-Xmx1500m -XX:+UseCompactObjectHeaders -Dstdout.encoding=UTF-8" \
  docs/known-trains.txt "${files[@]}" \
  | { grep -vE '^[0-9:.]+ \[main\] INFO' || true; }

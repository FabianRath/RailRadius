#!/usr/bin/env bash
# Refreshes live GTFS data, compares the served SearchSnapshot and deploys the data only if it stayed identical.
# The caller supplies the previous same-result dump; the script never builds or deletes a store on its own.
# Usage:
#   scripts/data-refresh.sh <baseline same-result snapshot>
#   RAILRADIUS_SNAPSHOT_BASELINE=... scripts/data-refresh.sh
set -euo pipefail
cd "$(dirname "$0")/.."

host_url=${RAILRADIUS_URL:-http://localhost:8080}
baseline=${1:-${RAILRADIUS_SNAPSHOT_BASELINE:-}}
set_name=${RAILRADIUS_SNAPSHOT_SET:-full}
today=${RAILRADIUS_SNAPSHOT_TODAY:-$(date -u +%F)}
store=${RAILRADIUS_SNAPSHOT_STORE:-backend/data/gtfs-store.bin}
candidate=${RAILRADIUS_SNAPSHOT_OUT:-backend/data/snapshots/$set_name-$today.same-result.txt.gz}

say() { echo "data-refresh: $*"; }
die() { echo "data-refresh: $*" >&2; exit 1; }

(( $# <= 1 )) || die "usage: $0 [baseline same-result snapshot]"
[[ -n "$baseline" ]] || die "set RAILRADIUS_SNAPSHOT_BASELINE or pass the previous snapshot"

resolve_repo_path() {
  local path=$1
  [[ -f "$path" ]] && { echo "$path"; return; }
  [[ -f "backend/$path" ]] && { echo "backend/$path"; return; }
  [[ "$path" == /* ]] && die "snapshot not found: $path"
  die "snapshot not found: $path"
}
resolve_maven_path() {
  local path=$1
  [[ "$path" == backend/* ]] && path=${path#backend/}
  echo "$path"
}

baseline=$(resolve_repo_path "$baseline")
mkdir -p "$(dirname "$candidate")"

admin_header=(-H "X-Admin-Token: ${RAILRADIUS_ADMIN_TOKEN:-dev}")

say "downloading feeds whose zips are missing or outdated"
downloads=$(curl -fsS "${admin_header[@]}" -X POST \
  "$host_url/api/admin/feeds/download-outdated") || die "feed download failed"
if grep -qE '"(outcome|Outcome)"[[:space:]]*:[[:space:]]*"(BUSY|REJECTED)"' <<< "$downloads"; then
  die "a feed download was rejected or blocked: $downloads"
fi

say "reloading GTFS and rebuilding the binary store"
curl -fsS "${admin_header[@]}" -X POST "$host_url/api/admin/reload-gtfs" >/dev/null \
  || die "GTFS reload failed"

say "writing same-result snapshot $candidate"
candidate_maven=$(resolve_maven_path "$candidate")
store_maven=$(resolve_maven_path "$store")
mvn -q -f backend/pom.xml spring-boot:run \
  -Dspring-boot.run.main-class=com.railradius.service.SearchSnapshot \
  "-Dspring-boot.run.jvmArguments=-Xmx3g -XX:+UseCompactObjectHeaders" \
  "-Dspring-boot.run.arguments=$store_maven $set_name $today $candidate_maven same-result"
[[ -f "$candidate" ]] || die "snapshot was not written: $candidate"

snapshot_cmp() {
  if [[ $1 == *.gz && $2 == *.gz ]]; then
    cmp -s <(gzip -dc "$1") <(gzip -dc "$2")
  elif [[ $1 == *.gz ]]; then
    cmp -s <(gzip -dc "$1") "$2"
  elif [[ $2 == *.gz ]]; then
    cmp -s "$1" <(gzip -dc "$2")
  else
    cmp -s "$1" "$2"
  fi
}

if snapshot_cmp "$baseline" "$candidate"; then
  say "snapshot unchanged: $candidate"
else
  say "snapshot CHANGED: deployment stopped"
  say "baseline: $baseline"
  say "candidate: $candidate"
  exit 2
fi

say "deploying data"
scripts/deploy.sh data

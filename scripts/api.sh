#!/usr/bin/env bash
# Shortcuts for the RailRadius backend API (default http://localhost:8080).
# Usage: scripts/api.sh <command> [args]     e.g. scripts/api.sh search wien
set -euo pipefail
BASE="${RAILRADIUS_URL:-http://localhost:8080}"
# Admin calls send RAILRADIUS_ADMIN_TOKEN; "dev" matches the dev profile's default. reach sends it too, so it is never
# rate limited
admin() { curl -s -H "X-Admin-Token: ${RAILRADIUS_ADMIN_TOKEN:-dev}" "$@"; }

case "${1:-help}" in
  health)        curl -s "$BASE/api/health" ;;
  stats)         curl -s "$BASE/api/stats" ;;
  # The text goes to curl as its input: as an argument, Git Bash hands it to curl with umlauts that are not UTF-8
  search)        query=${2:?query}
                 printf %s "$query" | curl -sG "$BASE/api/stations/search" --data-urlencode q@- \
                   --data-urlencode "limit=${3:-10}" ;;
  station)       curl -s "$BASE/api/stations/${2:?stationId}" ;;
  # reach <stationId> <maxTransfers> [minTransferMin] [maxTransferMin] -> prints the "done" event only
  reach)         admin -N "$BASE/api/reachability/stations?stationId=${2:?stationId}&maxTransfers=${3:?maxTransfers}${4:+&minTransferMinutes=$4}${5:+&maxTransferMinutes=$5}" | grep -A1 '^event:done' ;;
  cache-stats)   admin "$BASE/api/admin/cache-stats" ;;
  usage)         admin "$BASE/api/admin/usage" ;;
  start-counts)  admin "$BASE/api/admin/start-counts" ;;
  gtfs-stats)    admin "$BASE/api/admin/gtfs-stats" ;;
  # Feed update center: validity of every zip; downloads replace zips (old one kept in previous/), then reload-gtfs
  feeds)         admin "$BASE/api/admin/feeds" ;;
  feeds-storage) admin "$BASE/api/admin/feeds/storage" ;;
  feed-download) admin -X POST "$BASE/api/admin/feeds/${2:?source}/download" ;;
  feeds-download-outdated) admin -X POST "$BASE/api/admin/feeds/download-outdated" ;;
  # Slow / destructive: full GTFS reparse (minutes), cache deletion
  reload-gtfs)   admin -X POST "$BASE/api/admin/reload-gtfs" ;;
  clear-gtfs)    admin -X DELETE "$BASE/api/admin/gtfs-cache" ;;
  # Frontend debug overlay (shows all stations, picked up within ~2 s by a browser logged in as dev)
  debug-on)      admin -X POST "$BASE/api/admin/debug/trigger" ;;
  debug-off)     admin -X DELETE "$BASE/api/admin/debug/trigger" ;;
  debug-status)  admin "$BASE/api/admin/debug/status" ;;
  # Aggregate meters (#314): without a name the list of names, else one meter, e.g. metrics railradius.search.
  # A counted meter exists only from the first event it counts, so before that the server answers an empty 404
  metrics)
    response=$(curl -s -w '\n%{http_code}' "$BASE/actuator/metrics${2:+/$2}")
    if [[ "${response##*$'\n'}" != 404 ]]; then printf '%s' "${response%$'\n'*}"
    elif [[ -n "${2:-}" ]]; then echo "No meter $2 yet: it appears with the first event it counts (metrics lists the names)"
    else echo "No metrics endpoint: the server predates #314"; fi ;;
  *) sed -n '2,3p' "$0"; grep -oE '^  [a-z-]+\)' "$0" | tr -d ') ' | paste -sd' ' ;;
esac
echo

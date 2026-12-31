#!/usr/bin/env bash
# Writes the cities a search can start from as a whole (#423), backend/src/main/resources/cities.txt: those listed in
# scripts/city-list/by-hand.txt, and every other city of OSM with at least 250,000 people that has two stations or more
# by the rule in CityStationRule, but for scripts/city-list/exceptions.txt. Run it when the data refresh's report names
# stations of cities.txt that are gone, or a new feed brings new cities, then read the diff: outside China, a station
# without the city's name can be a neighbour's. The cities keep their IDs, and the log names those that are gone.
# Takes about 20 s and 3 GB; needs Java 25, Maven and the planet's names copy (scripts/rail-extract.sh).
# Usage: scripts/city-list.sh [<full store>]   default: backend/data/gtfs-store.bin
# RAIL_TILES_WORK as in scripts/rail-tiles.sh.
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/lib/backend-jar.sh
STORE=${1:-backend/data/gtfs-store.bin}
[[ -f "$STORE" ]] || { echo "No store at $STORE" >&2; exit 1; }

hold_lock "$WORK/.lock"
current_copy planet names world
jar=$(backend_jar)
java_tool "$jar" CityListBuild "-Xmx3g -XX:+UseCompactObjectHeaders" "$(native_path "$STORE")" \
  scripts/city-list/by-hand.txt scripts/city-list/exceptions.txt backend/src/main/resources/cities.txt \
  "$(native_path "$copy")"

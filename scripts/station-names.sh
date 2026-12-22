#!/usr/bin/env bash
# Builds what station names in the interface languages are made from (#205): reads the places and stations of the
# OSM extracts that scripts/rail-tiles.sh downloads (run that first), from the same work dir (RAIL_TILES_WORK), via
# their names copies (scripts/rail-extract.sh), brings the Wikipedia titles of their cities and towns up to date in
# backend/data/station-names/wikipedia-titles.json, asking Wikidata only for places that file lacks or holds for too
# long, and writes backend/data/station-names.json with its build info, which the backend reads at start. The
# languages are those of the interface's catalogues (frontend/js/i18n/). Needs Java 25, Maven, osmium-tool and access
# to query.wikidata.org.
# world: the planet's names copy, which covers every feed.
# Usage: scripts/station-names.sh [europe|world]
set -euo pipefail
cd "$(dirname "$0")/.."
WORK=${RAIL_TILES_WORK:-backend/data/osm-rail}
TITLES=backend/data/station-names/wikipedia-titles.json
DATA=backend/data/station-names.json
if [[ "${1:-}" == europe ]]; then
  NAMES="europe"
elif [[ "${1:-}" == world ]]; then
  NAMES="planet"
else
  NAMES="austria hungary slovakia"
fi
native_path() { cygpath -m "$1" 2> /dev/null || echo "$1"; }

extracts=()
for name in $NAMES; do
  extract="$WORK/$name.osm.pbf"
  copy="$WORK/$name.names.osm.pbf"
  if [[ -f "$extract" ]]; then
    scripts/rail-extract.sh "$extract"
  elif [[ ! -f "$copy" ]]; then
    echo "Missing $extract: run scripts/rail-tiles.sh ${1:-} first" >&2
    exit 1
  fi
  extracts+=("$(native_path "$copy")")
done
languages=$(ls frontend/js/i18n/*.js | xargs -n 1 basename | sed 's/\.js$//' | paste -sd, -)
mkdir -p "$(dirname "$TITLES")"
mvn -q -f backend/pom.xml package -DskipTests
jar=$(ls backend/target/railradius-backend-*.jar)
java -cp "$(native_path "$jar")" -Dloader.main=com.railradius.service.StationNameSources \
  org.springframework.boot.loader.launch.PropertiesLauncher "$(native_path "$TITLES")" "$(native_path "$DATA")"   "$languages" "${extracts[@]}"

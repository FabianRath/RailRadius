#!/usr/bin/env bash
# Writes the country borders CountryLocator reads, backend/src/main/resources/borders/countries.geojson (#257): every
# Natural Earth 1:10m admin-0 country with a station of the given feeds or within 5 km of one, coordinates rounded to
# 4 decimals. The whole world at 1:10m is too big for a resource. Run it after adding a feed outside the countries
# the file has, on all the data the app loads, then reload the GTFS (the countries are set at a load from the zips).
# Downloads Natural Earth's countries (pinned release, from its GitHub repository) into backend/data/borders/ when
# missing. Needs unzip and Node.
# Usage: scripts/borders.sh [feed folder...]   (default: every backend/data/gtfs* folder: full, dev and mini data)
set -euo pipefail
cd "$(dirname "$0")/.."
NATURAL_EARTH_VERSION=v5.1.2
WORK=backend/data/borders
COUNTRIES="$WORK/ne_10m_admin_0_countries-$NATURAL_EARTH_VERSION.geojson"
OUT=backend/src/main/resources/borders/countries.geojson

mkdir -p "$WORK"
if [[ ! -f "$COUNTRIES" ]]; then
  echo "Downloading Natural Earth $NATURAL_EARTH_VERSION countries"
  # A .part file first, so an interrupted download is never taken for a finished one
  curl -fL --retry 3 -o "$COUNTRIES.part" \
    "https://raw.githubusercontent.com/nvkelso/natural-earth-vector/$NATURAL_EARTH_VERSION/geojson/ne_10m_admin_0_countries.geojson"
  mv "$COUNTRIES.part" "$COUNTRIES"
fi

if (( $# == 0 )); then set -- backend/data/gtfs*/; fi
STOPS="$WORK/stops.txt"
: > "$STOPS"
zips=0
for folder in "$@"; do
  for zip in "$folder"/gtfs_*.zip; do
    [[ -f "$zip" ]] || continue
    # At the top level or in one top-level folder (the ÖBB zip has one), as GtfsCsvReader.findEntry looks
    entry=stops.txt
    # No grep -q or -m: an early exit would end unzip with SIGPIPE, which pipefail counts as a failure
    unzip -Z1 "$zip" | grep -x stops.txt > /dev/null \
      || entry=$(unzip -Z1 "$zip" | grep -E '^[^/]+/stops\.txt$' | sed -n 1p)
    unzip -p "$zip" "$entry" >> "$STOPS"
    # A file without a last line break would glue its last row to the next feed's header
    echo >> "$STOPS"
    zips=$((zips + 1))
  done
done
if (( zips == 0 )); then
  echo "No gtfs_*.zip in $*" >&2
  exit 1
fi
echo "Stops of $zips feeds"
node scripts/borders.mjs "$COUNTRIES" "$STOPS" "$OUT"

# Sourced by the scripts that run a build tool of the backend, from the repo root.
source "$(dirname "${BASH_SOURCE[0]}")/work-lock.sh"

# The countries the map files of the dev area cover (Geofabrik's names)
DEV_AREA="austria hungary slovakia"
# Where the map scripts keep the extracts and what is made of them
WORK=${RAIL_TILES_WORK:-backend/data/osm-rail}

# check_area <area>: refuses an unknown one, which the map scripts would take for the dev area and build that over the
# files of Europe or the world
check_area() {
  case "$1" in
    "" | europe | world) ;;
    *) echo "Unknown area '$1': europe, world, or none for the dev area" >&2; exit 2 ;;
  esac
}

# fetch <url> <file>: downloads to a .part file first, so an interrupted download is never taken for a finished one
fetch() {
  [[ -f "$2" ]] && return
  echo "Downloading $1"
  curl -fL --retry 3 -o "$2.part" "$1"
  mv "$2.part" "$2"
}

# extract_bounds <extract>...: the tiles' bounds, the union of the extracts' header boxes (needs osmium-tool). osmium
# merge writes no box, and Planetiler would then take the whole world, so MapLibre would ask for tiles far outside the
# data. Cut to Web Mercator's latitudes: the planet's box reaches ±90°, which MapLibre can't project, and it then draws
# no basemap at all (#104)
extract_bounds() {
  local extract
  for extract; do osmium fileinfo -g header.boxes "$extract"; done | tr -d '()\r' | awk -F, '
    NR == 1 || $1 < w { w = $1 } NR == 1 || $2 < s { s = $2 } NR == 1 || $3 > e { e = $3 } NR == 1 || $4 > n { n = $4 }
    END { m = 85.0511; print w "," (s < -m ? -m : s) "," e "," (n > m ? m : n) }'
}

# The path as Java reads it: with its drive letter on Windows
native_path() { cygpath -m "$1" 2> /dev/null || echo "$1"; }

# java_tool <jar> <class of com.railradius.service> "<JVM options>" <arguments>...: runs a tool of the backend, which
# ends with exit code 124 after JAVA_LIMIT, if that is set
java_tool() {
  local jar=$1 class=$2 options=$3
  shift 3
  ${JAVA_LIMIT:+timeout "$JAVA_LIMIT"} java $options -cp "$(native_path "$jar")" -Dloader.main="com.railradius.service.$class" \
    org.springframework.boot.loader.launch.PropertiesLauncher "$@"
}

# A file's size and time, which stand for its content where hashing it would take too long
file_state() { stat -L -c '%s %.9Y' "$1"; }

# current_copy <name> rail|names <area>: brings the small copy of $WORK/<name>.osm.pbf up to date and sets copy to its
# path. Without the extract the copy that is there will do; the area is what to download the extract with.
current_copy() {
  local extract=$WORK/$1.osm.pbf area=$3
  # The world's track also needs the Europe extract, which the world's tiles, made of the planet, don't download
  [[ $1 != europe ]] || area="europe extracts"
  copy=$WORK/$1.$2.osm.pbf
  if [[ -f "$extract" ]]; then
    scripts/rail-extract.sh "$extract"
  elif [[ ! -f "$copy" ]]; then
    echo "Missing $extract: run scripts/rail-tiles.sh $area first" >&2
    exit 1
  fi
}

# Prints the backend's jar, packaged first unless it is the one that the last packaging here finished and no source is
# newer than that packaging's start: one saved while Maven runs may be missing in the jar. A deleted source makes its
# folder newer. The marker file holds the jar's state and has the time of the start. One packaging at a time, as two
# write the same files: the function's body is a subshell, which gives up the lock as it returns. Every step has its
# own way out, as set -e does not work inside $(backend_jar).
backend_jar() (
  hold_lock backend/target/.packaging.lock
  marker=backend/target/railradius-backend.packaged started=backend/target/railradius-backend.packaging
  jar=$(ls backend/target/railradius-backend-*.jar 2> /dev/null || true)
  if [[ -f "$jar" && "$(cat "$marker" 2> /dev/null)" == "$(file_state "$jar")" && -z "$(newer_source "$marker")" ]]
  then
    echo "$jar"
    return
  fi
  mkdir -p backend/target || return 1
  # Left by a packaging that was cut off, or during which a source was saved: the class of that source may be as new as
  # the source but not of it, and Maven would keep it
  [[ ! -f "$started" ]] || rm -rf backend/target/classes || return 1
  touch "$started" || return 1
  mvn -q -f backend/pom.xml package -Dmaven.test.skip=true >&2 || return 1
  newer=$(newer_source "$started")
  if [[ -n "$newer" ]]; then
    # Once: a time in the future stays newer than every packaging
    [[ -z "${1:-}" ]] || { echo "$newer is newer than the packaging again: is its time in the future?" >&2; return 1; }
    echo "A source was saved while the backend was packaged: packaging it again" >&2
    backend_jar again
    return
  fi
  jar=$(ls backend/target/railradius-backend-*.jar) || return 1
  file_state "$jar" > "$marker.part" && touch -r "$started" "$marker.part" && mv "$marker.part" "$marker" \
    && rm "$started" || return 1
  echo "$jar"
)

# The first of the backend's sources that is newer than this file, if any
newer_source() { find backend/pom.xml backend/src/main -newer "$1" -print -quit; }

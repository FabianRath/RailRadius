#!/usr/bin/env bash
# Checks what scripts/known-trains.sh hands to the check, with a stand-in for java: a date alone is the day to check the
# default store on, not a store.
# Usage: scripts/test/known-trains-test.sh
source "$(dirname "$0")/lib.sh"
bin=$dir/bin
calls=$dir/calls
mkdir -p "$bin"
stub java

# handed <arguments>...: what the check gets after the facts file
handed() {
  : > "$calls"
  PATH="$bin:$PATH" JAR=stand-in.jar scripts/known-trains.sh "$@" > /dev/null
  sed -n 's/.* docs\/known-trains\.txt //p' "$calls"
}
expect() { # expect <handed> <argument>...
  local want=$1 got
  shift
  got=$(handed "$@")
  [[ "$got" == "$want" ]] || fail "'$*' hands '$got', not '$want'"
}
expect "backend/data/gtfs-store.bin"
expect "backend/data/gtfs-store.bin 2027-01-31" 2027-01-31
expect "new.bin served.bin 2027-01-31" new.bin served.bin 2027-01-31
echo "known-trains: all checks passed"

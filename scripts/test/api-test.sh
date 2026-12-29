#!/usr/bin/env bash
# Checks what scripts/api.sh search asks for, with a stand-in for curl: the whole search text is URL-encoded by curl as
# the query, spaces, & and umlauts included.
# Usage: scripts/test/api-test.sh
source "$(dirname "$0")/lib.sh"
bin=$dir/bin
calls=$dir/calls
mkdir -p "$bin"
# One argument per line, then what came in
stub curl 'printf "arg %s\n" "$@" >> "'"$calls"'"; echo "input $(cat)" >> "'"$calls"'"'

PATH="$bin:$PATH" RAILRADIUS_URL=http://localhost:1 scripts/api.sh search 'zürich hbf&x' 3 > /dev/null
for line in 'arg -sG' 'arg http://localhost:1/api/stations/search' 'arg q@-' 'arg limit=3' 'input zürich hbf&x'; do
  grep -qxF -- "$line" "$calls" || fail "curl was not handed '$line': $(cat "$calls")"
done
echo "api: all checks passed"

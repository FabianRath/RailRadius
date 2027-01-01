# Sourced first by the shell suites: strict mode, the repo root as working directory, a scratch folder that is removed
# at the end, and what they share.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
# On its own line, so that a failure ends the suite: cd to an empty name stays here, and the trap would remove the repo
dir=$(mktemp -d)
# As bash writes it, for PATH: a drive letter has a colon
dir=$(cd "$dir" && pwd)
trap "rm -rf '$dir'" EXIT

fail() { echo "FAIL: $1" >&2; exit 1; }

# stub <name or path> [body]: an executable that stands in for a command, a bare name in $bin. It logs its call to
# $calls, then runs the body. /bin/bash, as env costs a second process per call on Windows
stub() {
  local path=$1
  [[ $path == */* ]] || path=$bin/$path
  printf '#!/bin/bash\necho "%s $*" >> "%s"\n%s\n' "${path##*/}" "$calls" "${2:-}" > "$path"
  chmod +x "$path"
}

# A date that counts, so that runs within one second still name their folders apart: each call is a second later than the
# one before, in the format asked for
stub_counting_date() {
  stub date "n=\$(( \$(cat '$bin/.date-count' 2> /dev/null || echo 0) + 1 )); echo \$n > '$bin/.date-count'
exec '$(command -v date)' -d \"@\$((1700000000 + n))\" \"\$@\""
}

#!/usr/bin/env bash
# Checks that scripts/check-guidelines.sh names the scripts that Linux could not start, in a git repo of its own set up
# as on Windows, where git does not see the permission.
# Usage: scripts/test/check-guidelines-test.sh
source "$(dirname "$0")/lib.sh"
root=$dir/repo
mkdir -p "$root/scripts" "$root/frontend/css" "$root/frontend/js"
cp scripts/check-guidelines.sh "$root/scripts/"
cd "$root"
echo "export const NAME = 'api';" > frontend/js/api.js
printf '#!/usr/bin/env bash\necho started\n' > scripts/new.sh
printf '# Sourced, so it needs no permission\n#!/not/the/first/line\n' > scripts/sourced.sh
git init -q
git config core.fileMode false
git config core.autocrlf false
git add .
git update-index --chmod=+x scripts/check-guidelines.sh

! bash scripts/check-guidelines.sh 2> "$dir/err.txt" || fail "a script without the permission passed"
[[ "$(grep '^scripts/' "$dir/err.txt")" == scripts/new.sh ]] || fail "not only new.sh named: $(cat "$dir/err.txt")"

git update-index --chmod=+x scripts/new.sh
bash scripts/check-guidelines.sh || fail "stopped although every script has the permission"
echo "check-guidelines: all checks passed"

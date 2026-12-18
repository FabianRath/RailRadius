#!/usr/bin/env bash
# Checks scripts/data-refresh.sh with stand-ins: every earlier failure stops the chain, a changed same-result snapshot
# prevents deployment, and an identical snapshot permits one data deploy. It never calls the real API or mvn.
set -euo pipefail
cd "$(dirname "$0")/../.."
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
repo=$dir/repo
bin=$dir/bin
calls=$dir/calls
mkdir -p "$repo/scripts/test" "$repo/backend/data/snapshots" "$repo/backend/data" "$bin"
cp scripts/data-refresh.sh "$repo/scripts/"
cat > "$repo/scripts/deploy.sh" <<'EOF'
#!/usr/bin/env bash
echo "deploy $*" >> "$(dirname "$0")/../../calls"
exit "${DEPLOY_FAIL:-0}"
EOF
chmod +x "$repo/scripts/deploy.sh"

stub() {
  printf '#!/usr/bin/env bash\necho "%s $*" >> "%s"\n%s\n' "$1" "$calls" "${2:-}" > "$bin/$1"
  chmod +x "$bin/$1"
}
stub curl 'if [[ "$*" == *"/feeds/download-outdated"* ]]; then
  [[ -z "${DOWNLOAD_BUSY:-}" ]] || { echo "[{\"outcome\":\"BUSY\"}]" ; exit 0; }
  echo "[]"
elif [[ "$*" == *"/reload-gtfs"* ]]; then
  [[ -z "${RELOAD_FAIL:-}" ]] || exit 22
  echo "{\"message\":\"reloaded\"}"
else exit 1
fi'
stub mvn 'arg=""
for item in "$@"; do [[ "$item" == -*spring-boot.run.arguments=* ]] && arg=$item; done
candidate=$(printf "%s" "$arg" | sed -n "s/.*-Dspring-boot.run.arguments=.* [^ ]* [^ ]* \\([^ ]*\\) same-result/\1/p")
[[ -n "$candidate" ]] || exit 1
mkdir -p "'"$repo"'/backend/$(dirname "$candidate")"
if [[ -n "${SNAPSHOT_CHANGE:-}" ]]; then echo changed > "'"$repo"'/backend/$candidate"; else echo same > "'"$repo"'/backend/$candidate"; fi'
stub deploy 'exit "${DEPLOY_FAIL:-0}"'

echo same > "$repo/backend/data/snapshots/baseline.txt"
echo store > "$repo/backend/data/gtfs-store.bin"
run() {
  : > "$calls"
  (cd "$repo" && RAILRADIUS_SNAPSHOT_OUT=backend/data/snapshots/candidate.txt \
    PATH="$bin:$PATH" scripts/data-refresh.sh backend/data/snapshots/baseline.txt)
}

run > /dev/null
grep -q '^curl .*download-outdated' "$calls" || fail=1
grep -q '^curl .*reload-gtfs' "$calls" || fail=1
grep -q '^mvn .*spring-boot.run.main-class=com.railradius.service.SearchSnapshot' "$calls" || fail=1
grep -qx 'deploy data' "$calls" || fail=1
[[ -z "${fail:-}" ]] || { echo "identical snapshot did not run the full chain" >&2; exit 1; }

: > "$calls"
if (cd "$repo" && SNAPSHOT_CHANGE=1 RAILRADIUS_SNAPSHOT_OUT=backend/data/snapshots/candidate.txt \
  PATH="$bin:$PATH" scripts/data-refresh.sh backend/data/snapshots/baseline.txt) \
  >/dev/null 2>&1; then echo "changed snapshot deployed" >&2; exit 1; fi
! grep -q '^deploy ' "$calls" || { echo "changed snapshot reached deploy" >&2; exit 1; }

: > "$calls"
if (cd "$repo" && DOWNLOAD_BUSY=1 RAILRADIUS_SNAPSHOT_OUT=backend/data/snapshots/candidate.txt \
  PATH="$bin:$PATH" scripts/data-refresh.sh backend/data/snapshots/baseline.txt) \
  >/dev/null 2>&1; then echo "busy download continued" >&2; exit 1; fi
grep -q '^curl .*download-outdated' "$calls" || { echo "busy download did not start" >&2; exit 1; }
! grep -q '^curl .*reload-gtfs' "$calls" || { echo "busy download reached reload" >&2; exit 1; }
! grep -q '^mvn ' "$calls" || { echo "busy download reached snapshot" >&2; exit 1; }
! grep -q '^deploy ' "$calls" || { echo "busy download reached deploy" >&2; exit 1; }

: > "$calls"
if (cd "$repo" && RELOAD_FAIL=1 RAILRADIUS_SNAPSHOT_OUT=backend/data/snapshots/candidate.txt \
  PATH="$bin:$PATH" scripts/data-refresh.sh backend/data/snapshots/baseline.txt) \
  >/dev/null 2>&1; then echo "reload failure continued" >&2; exit 1; fi
grep -q '^curl .*reload-gtfs' "$calls" || { echo "reload failure did not start" >&2; exit 1; }
! grep -q '^mvn ' "$calls" || { echo "reload failure reached snapshot" >&2; exit 1; }
! grep -q '^deploy ' "$calls" || { echo "reload failure reached deploy" >&2; exit 1; }

: > "$calls"
if (cd "$repo" && DEPLOY_FAIL=9 RAILRADIUS_SNAPSHOT_OUT=backend/data/snapshots/candidate.txt \
  PATH="$bin:$PATH" scripts/data-refresh.sh backend/data/snapshots/baseline.txt) \
  >/dev/null 2>&1; then echo "failed deploy succeeded" >&2; exit 1; fi
grep -qx 'deploy data' "$calls" || { echo "deploy failure was not attempted" >&2; exit 1; }

echo "data-refresh: all checks passed"

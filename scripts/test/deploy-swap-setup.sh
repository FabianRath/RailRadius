# Sourced by the two suites of scripts/deploy-swap.sh: a fake root with stand-ins for systemctl, curl, date and the
# owner changes, holding an old jar, store and page.
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
root=$dir/root
bin=$dir/bin
calls=$dir/calls
app=$root/opt/railradius
incoming=$root/var/lib/railradius-deploy/incoming
mkdir -p "$bin" "$app/data" "$app/frontend" "$app/lib" "$incoming"
cp scripts/lib/work-lock.sh "$app/lib/"

stub systemctl
stub chown
stub curl '[[ ! -f "'"$dir"'/unhealthy" ]]'
# Data deploys name a folder by the second
stub_counting_date

# A start that never gets healthy is waited for: health_timeout=1 shortens that where no healthy one follows
run() {
  : > "$calls"
  PATH="$bin:$PATH" DEPLOY_ROOT=$root DEPLOY_HEALTH_TIMEOUT=${health_timeout:-2} DEPLOY_POLL_SECONDS=0.1 scripts/deploy-swap.sh "$@"
}
# No input: with no file to name, sha256sum would read it, and wait for ever in a terminal
sums() { (cd "$incoming" && sha256sum -- $(ls | grep -vx SHA256SUMS) > SHA256SUMS < /dev/null); }
upload() { # upload <name> <content>...
  while (( $# )); do printf '%s' "$2" > "$incoming/$1"; shift 2; done
  sums
}
frontend_tar() { # frontend_tar <index.html content>
  mkdir -p "$dir/fe/js"; printf '%s' "$1" > "$dir/fe/index.html"; echo 'x' > "$dir/fe/js/main.js"
  # Dated long before what is served, like files of an older checkout
  touch -d 2020-01-01 "$dir/fe/index.html" "$dir/fe/js/main.js"
  tar -cf "$incoming/frontend.tar" -C "$dir/fe" .
}

echo 'old jar' > "$app/railradius.jar"
echo 'old store' > "$app/data/gtfs-store.bin"
echo 'old page' > "$app/frontend/index.html"

store() { cat "$app/data/gtfs-store.bin"; }
# stops_at <command> <n>: that command fails from its nth call on, as when the disk is full or the process killed
stops_at() {
  printf '#!/bin/bash\necho x >> "%s/count"\n(( $(wc -l < "%s/count") < %s )) || exit 1\nexec %s "$@"\n' \
    "$dir" "$dir" "$2" "$(PATH=${PATH#"$bin":} command -v "$1")" > "$bin/$1"
  chmod +x "$bin/$1"
  rm -f "$dir/count"
}

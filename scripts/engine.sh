#!/usr/bin/env bash
# The browser engine (#273): engine/, the search in Rust, built to WebAssembly into the gitignored frontend/engine/
# (search.wasm and its loader engine.js), where the page runs it (#12). Without that build the page searches on the
# server. check: the engine's unit tests, then the build check (#10, engine/js/check.mjs) that it finds exactly what
# the server's Java search finds on gtfs-mini; it reads what the backend's tests leave in
# backend/target/browser-engine-check/, so run `mvn -q -f backend/pom.xml test` first. Needs cargo with the
# wasm32-unknown-unknown target (from ~/.cargo/bin when that is not on the PATH) and Node.
# Usage: scripts/engine.sh build|check|verify   (verify: build, then check)
set -euo pipefail
cd "$(dirname "$0")/.."
[[ -d "$HOME/.cargo/bin" ]] && PATH="$HOME/.cargo/bin:$PATH"

MANIFEST=engine/Cargo.toml
WASM=engine/target/wasm32-unknown-unknown/release/railradius_engine.wasm
OUT=frontend/engine
CHECK_DIR=backend/target/browser-engine-check

build() {
  cargo build --quiet --release --target wasm32-unknown-unknown --manifest-path "$MANIFEST"
  rm -rf "$OUT"
  mkdir -p "$OUT"
  cp "$WASM" "$OUT/search.wasm"
  cp engine/js/engine.js "$OUT/engine.js"
}

check() {
  cargo test --quiet --manifest-path "$MANIFEST"
  node engine/js/check.mjs "$OUT" "$CHECK_DIR"
}

case "${1:-}" in
  build) build ;;
  check) check ;;
  verify) build; check ;;
  *) echo "Usage: scripts/engine.sh build|check|verify" >&2; exit 2 ;;
esac

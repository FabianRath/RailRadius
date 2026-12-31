#!/usr/bin/env bash
# The search in Rust (#273): engine/, built to WebAssembly into the gitignored frontend/engine/ (search.wasm, unpack.wasm and
# the scripts that load them and run their threads), where the page runs it (#12), and as a native library into engine/target/release/, which the
# server searches with through FFM (railradius.search.engine-dir). Without the WebAssembly the page searches on the
# server; without the native library the server does not start and the backend's tests that search fail. test: the
# engine's unit tests. check-browser: the build check (#10, engine/js/check.mjs) that the browser engine shows exactly
# what the server shows on gtfs-mini; check: both, one after the other (CI runs test beside the backend's tests).
# The build check reads what the backend's tests leave in backend/target/browser-engine-check/, so run
# `mvn -q -f backend/pom.xml test` first. Needs cargo with the wasm32-wasip1-threads target (from ~/.cargo/bin when
# that is not on the PATH) and Node.
# Usage: scripts/engine.sh build|test|check|check-browser
set -euo pipefail
cd "$(dirname "$0")/.."
[[ -d "$HOME/.cargo/bin" ]] && PATH="$HOME/.cargo/bin:$PATH"

MANIFEST=engine/Cargo.toml
WASM_TARGET=engine/target/browser
WASM=$WASM_TARGET/wasm32-wasip1-threads/release/railradius_engine.wasm
UNPACKER_TARGET=engine/target/unpacker
# Shared memory is made by the page (engine/js/engine.js), with this much at first and at most: 4 MiB and 512 MiB
MEMORY_FLAGS="-C link-arg=--initial-memory=4194304 -C link-arg=--max-memory=536870912"
OUT=frontend/engine
CHECK_DIR=backend/target/browser-engine-check

build() {
  # Side by side, as each build uses one processor; in a target folder of its own, as cargo locks the one it builds in
  RUSTFLAGS="$MEMORY_FLAGS" cargo build --quiet --release --lib --target wasm32-wasip1-threads \
    --manifest-path "$MANIFEST" --target-dir "$WASM_TARGET" &
  local wasm_build=$!
  # The unpacker of the packed timetable file (#486), a module of its own that only pages that take that file load
  RUSTFLAGS="$MEMORY_FLAGS" cargo build --quiet --release --lib --target wasm32-wasip1-threads --features unpacker \
    --manifest-path "$MANIFEST" --target-dir "$UNPACKER_TARGET" &
  local unpacker_build=$!
  # A panic in the server's engine unwinds into an error, where the browser's aborts (engine/src/native.rs)
  cargo build --quiet --release --manifest-path "$MANIFEST" --config 'profile.release.panic="unwind"'
  wait "$wasm_build"
  wait "$unpacker_build"
  rm -rf "$OUT"
  mkdir -p "$OUT"
  cp "$WASM" "$OUT/search.wasm"
  cp "$UNPACKER_TARGET/wasm32-wasip1-threads/release/railradius_engine.wasm" "$OUT/unpack.wasm"
  cp engine/js/engine.js engine/js/thread-worker.js engine/js/wasi.js "$OUT/"
}

unit_tests() { cargo test --quiet --manifest-path "$MANIFEST"; }

check_browser() {
  node engine/js/check.mjs "$OUT" "$CHECK_DIR"
}

case "${1:-}" in
  build) build ;;
  test) unit_tests ;;
  check) unit_tests && check_browser ;;
  check-browser) check_browser ;;
  *) echo "Usage: scripts/engine.sh build|test|check|check-browser" >&2; exit 2 ;;
esac

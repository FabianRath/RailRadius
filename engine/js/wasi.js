// The calls of WASI that Rust's standard library makes on wasm32-wasip1-threads: random numbers for its hash maps.
// Everything else it could ask for, files and clocks, is not there.
const NOT_SUPPORTED = 52;

export function wasi(module, memory) {
  const calls = {
    random_get(ptr, len) {
      // Random numbers can't be written into shared memory at once
      new Uint8Array(memory.buffer, ptr, len).set(crypto.getRandomValues(new Uint8Array(len)));
      return 0;
    },
    environ_sizes_get(countPtr, bytesPtr) {
      const view = new DataView(memory.buffer);
      view.setUint32(countPtr, 0, true);
      view.setUint32(bytesPtr, 0, true);
      return 0;
    },
    environ_get: () => 0
  };
  const asked = WebAssembly.Module.imports(module).filter(({ module: from }) => from === 'wasi_snapshot_preview1');
  return Object.fromEntries(asked.map(({ name }) => [name, calls[name] ?? (() => NOT_SUPPORTED)]));
}

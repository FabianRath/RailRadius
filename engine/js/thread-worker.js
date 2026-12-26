// A helper of the browser engine (engine.js): an instance of the same module on the same memory that runs the threads
// it is handed, one after the other. The engine's threads wait for their work inside the module.
import { wasi } from './wasi.js';

const decoder = new TextDecoder();

/** Says when it is ready, then never returns. */
export function runThreads({ module, memory, slots }, ready) {
  const { exports } = new WebAssembly.Instance(module, {
    env: { memory },
    wasi_snapshot_preview1: wasi(module, memory),
    wasi: { 'thread-spawn': () => -1 },
    engine: {
      on_round() {},
      panicked: (ptr, len) => console.error(decoder.decode(new Uint8Array(memory.buffer, ptr, len).slice()))
    }
  });
  ready();
  for (;;) {
    Atomics.wait(slots, 0, 0);
    exports.wasi_thread_start(slots[1], slots[2]);
    Atomics.store(slots, 0, 0);
  }
}

if (typeof DedicatedWorkerGlobalScope !== 'undefined') {
  self.onmessage = ({ data }) => runThreads(data, () => self.postMessage('ready'));
}

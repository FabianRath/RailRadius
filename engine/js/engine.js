// Loads the browser engine (#273), engine/ built to WebAssembly as search.wasm, and gives it the API the page's
// worker, the build check and the browser bench call: load, search, rides and stations. Strings go into the module's
// memory as UTF-8 and come back from its output buffer; a call the engine refuses throws its message. A panic traps
// the module, so the engine is then broken and every later call throws.
//
// It searches on several threads: the module is built for shared memory (target wasm32-wasip1-threads), and helpers,
// Web Workers of thread-worker.js, run it on the same memory and wait there for work. A browser shares memory only on a
// cross-origin isolated page (SecurityHeadersFilter); elsewhere load throws, and the page searches on the server.
// Without helpers it searches on the calling thread alone.
// scripts/engine.sh copies this file and those it needs next to search.wasm in frontend/engine/.
import { wasi } from './wasi.js';

const ERROR = -1;
const MAX_THREADS = 4;
// In pages of 64 KiB, as the module asks for (scripts/engine.sh): 4 MiB, and 2 GiB that it can never grow beyond, or less
// where a browser refuses that much
const INITIAL_MEMORY_PAGES = 64;
const MAX_MEMORY_PAGES = [32_768, 16_384, 8_192];
const HELPER_START_TIMEOUT_MS = 5000;
// Per helper: whether it has a thread to run, and that thread's number and argument
const SLOT_INTS = 3;
const encoder = new TextEncoder();
const decoder = new TextDecoder();

/** Processors less one, for the page and its map, and no more than four: more bring little. */
function sensibleThreads() {
  return Math.max(1, Math.min(MAX_THREADS, (navigator.hardwareConcurrency ?? 1) - 1));
}

function sharedMemory() {
  let refusal;
  for (const maximum of MAX_MEMORY_PAGES) {
    try {
      return new WebAssembly.Memory({ initial: INITIAL_MEMORY_PAGES, maximum, shared: true });
    } catch (error) {
      refusal = error;
    }
  }
  throw refusal;
}

/** Starts a helper; done once it waits for threads. */
async function startWorker(data) {
  const helper = new Worker(new URL('./thread-worker.js', import.meta.url), { type: 'module' });
  try {
    await new Promise((resolve, reject) => {
      helper.onmessage = resolve;
      helper.onerror = event => reject(new Error(event.message || 'it stopped'));
      setTimeout(() => reject(new Error('it did not answer')), HELPER_START_TIMEOUT_MS);
      helper.postMessage(data);
    });
  } catch (error) {
    helper.terminate();
    throw error;
  }
}

/**
 * Instantiates the engine's bytes to search on up to this many threads; answers `{ exports, threads }`: the engine's
 * calls, and on how many it searches.
 * startHelper starts one of thread-worker.js with the data it needs, and fails if that doesn't run.
 */
export async function load(bytes, { threads = sensibleThreads(), startHelper = startWorker } = {}) {
  let onRound = () => {};
  let panicMessage = null;
  let broken = null;
  const module = await WebAssembly.compile(bytes);
  const memory = sharedMemory();
  // Text in shared memory can't be decoded there
  const textAt = (ptr, len) => decoder.decode(new Uint8Array(memory.buffer, ptr, len).slice());
  const slots = new Int32Array(new SharedArrayBuffer(threads * SLOT_INTS * Int32Array.BYTES_PER_ELEMENT));
  const helpers = [];
  let lastThread = 0;
  /** Hands the thread to a helper that has none: the engine asks for no more than there are. */
  function spawn(argument) {
    if (helpers.length === 0) return ERROR;
    for (let i = 0; ; i = (i + 1) % helpers.length) {
      const slot = helpers[i] * SLOT_INTS;
      if (Atomics.load(slots, slot) !== 0) continue;
      slots[slot + 1] = ++lastThread;
      slots[slot + 2] = argument;
      Atomics.store(slots, slot, 1);
      Atomics.notify(slots, slot);
      return lastThread;
    }
  }
  // Before the helpers: the first instance on the memory sets up its data
  const { exports: wasm } = await WebAssembly.instantiate(module, {
    env: { memory },
    wasi_snapshot_preview1: wasi(module, memory),
    wasi: { 'thread-spawn': spawn },
    engine: {
      on_round: (ptr, len) => onRound(new Uint32Array(memory.buffer, ptr, len).slice()),
      panicked: (ptr, len) => { panicMessage = textAt(ptr, len); }
    }
  });
  wasm._initialize();
  await Promise.all(Array.from({ length: threads - 1 }, async (_, slot) => {
    try {
      await startHelper({ module, memory, slots: slots.subarray(slot * SLOT_INTS, (slot + 1) * SLOT_INTS) });
      helpers.push(slot);
    } catch (error) {
      console.warn('The browser engine searches without a helper:', error);
    }
  }));
  const threadCount = helpers.length + 1;
  wasm.use_threads(threadCount);

  /** Copies bytes into memory the engine frees: its address and length. */
  function pass(data) {
    const ptr = wasm.alloc(data.length);
    new Uint8Array(memory.buffer, ptr, data.length).set(data);
    return [ptr, data.length];
  }

  const passText = text => pass(encoder.encode(text));
  const output = () => textAt(wasm.output_ptr(), wasm.output_len());

  function call(name, ...args) {
    if (broken) throw new Error(broken);
    let value;
    try {
      value = wasm[name](...args);
    } catch (error) {
      broken = `The browser engine stopped: ${panicMessage ?? error}`;
      throw new Error(broken);
    }
    if (value === ERROR) throw new Error(output());
    return value;
  }

  return {
    threads: threadCount,
    exports: {
      /** Loads an unzipped region file (an Int8Array, Uint8Array or ArrayBuffer) for today (yyyy-mm-dd). */
      load(file, today) {
        const data = file instanceof ArrayBuffer ? new Uint8Array(file)
          : new Uint8Array(file.buffer, file.byteOffset, file.byteLength);
        call('load', ...pass(data), ...passText(today));
      },
      /**
       * Each round's newly shown stations go to roundRows as a Uint32Array of its own, four numbers each: the station's
       * place in stations(), its transfers, its minutes, and 1 if its path is only estimated. Answers how many it
       * showed.
       */
      search(startId, maxTransfers, minTransferMins, maxTransferMins, mode, horizon, maxJourneyMins, roundRows) {
        onRound = roundRows;
        try {
          return call('search', ...passText(startId), maxTransfers, minTransferMins, maxTransferMins, ...passText(mode),
              ...passText(horizon), maxJourneyMins);
        } finally {
          onRound = () => {};
        }
      },
      rides(stationId) {
        call('rides', ...passText(stationId));
        return output();
      },
      /** The loaded region's stations as JSON, in the order search numbers them. */
      stations() {
        call('stations');
        return output();
      }
    }
  };
}

// Loads the browser engine (#273), engine/ built to WebAssembly as search.wasm, and gives it the API the page's
// worker, the build check and the browser bench call: load, search, rides and stations. Its second module, unpack.wasm,
// unpacks the packed timetable file (#486) for `unpack`, on the same kind of memory and helpers. Strings go into the module's
// memory as UTF-8 and come back from its output buffer; a call the engine refuses throws its message. A panic traps
// the module, so the engine is then broken and every later call throws.
//
// It searches on several threads: the module is built for shared memory (target wasm32-wasip1-threads), and helpers,
// Web Workers of thread-worker.js, run it on the same memory and wait there for work. A browser shares memory only on a
// cross-origin isolated page (SecurityHeadersFilter); elsewhere load throws, and the page searches on the server.
// Without helpers it searches on the calling thread alone.
//
// The memory must not grow while helpers run (#473): older versions of V8 (13.6 in Chrome 136 and Node 24, no more in
// Chrome 161) tell the other threads late that it has, and one that copies into the new part until then stops with
// `memory access out of bounds`. So all of it is taken before the first helper starts, and a browser that refuses that
// much searches on one thread, whose memory may grow. Memory that nothing was written to takes none of the computer's.
// scripts/engine.sh copies this file and those it needs next to search.wasm in frontend/engine/.
import { wasi } from './wasi.js';

const ERROR = -1;
const MAX_THREADS = 4;
// The packed file's parts: its stop sequences, its stations and at most five groups of trips
const MAX_UNPACK_THREADS = 6;
// As the module asks for (scripts/engine.sh): 4 MiB, and 512 MiB that it can never grow beyond
const PAGE_BYTES = 65_536;
const INITIAL_MEMORY_PAGES = 64;
const MAX_MEMORY_PAGES = 8_192;
const HELPER_START_TIMEOUT_MS = 5000;
// Per helper: whether it has a thread to run, and that thread's number and argument
const SLOT_INTS = 3;
const encoder = new TextEncoder();
const decoder = new TextDecoder();

/** Processors less one, for the page and its map, and no more than asked for. */
function sensibleThreads(most) {
  return Math.max(1, Math.min(most, (navigator.hardwareConcurrency ?? 1) - 1));
}

/**
 * Grows the memory to its maximum, so that it can't grow any more; answers whether the browser gave that much. In one
 * large step, as Windows sets the whole memory aside once more for a moment at every step. The engine's allocator asks
 * for what it lacks, in whole pages: once it had to grow for some room, it grows for more by exactly the difference.
 */
function takeWholeMemory(wasm, memory) {
  const left = () => MAX_MEMORY_PAGES * PAGE_BYTES - memory.buffer.byteLength;
  const firstRoom = memory.buffer.byteLength;
  return wasm.reserve_memory(firstRoom) && wasm.reserve_memory(firstRoom + left()) && left() === 0;
}

/**
 * Starts a helper; done once it waits for threads, and answers how to end it. watchHelper gets the port on which it
 * says that it stopped.
 */
async function startWorker(data, watchHelper) {
  const helper = new Worker(new URL('./thread-worker.js', import.meta.url), { type: 'module' });
  const { port1, port2 } = new MessageChannel();
  try {
    await new Promise((resolve, reject) => {
      helper.onmessage = resolve;
      helper.onerror = event => reject(new Error(event.message || 'it stopped'));
      setTimeout(() => reject(new Error('it did not answer')), HELPER_START_TIMEOUT_MS);
      helper.postMessage({ ...data, stopped: port1 }, [port1]);
    });
  } catch (error) {
    helper.terminate();
    throw error;
  }
  watchHelper(port2);
  return () => helper.terminate();
}

/**
 * The helpers that run the engine's threads, for `count` threads with the calling one: `start` starts them, and `spawn`
 * is what the engine asks for a thread with.
 */
function helperThreads(count) {
  const slots = new Int32Array(new SharedArrayBuffer(count * SLOT_INTS * Int32Array.BYTES_PER_ELEMENT));
  const helpers = [];
  const enders = [];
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

  /** Starts the helpers on the module and its memory; answers on how many threads the engine can then search. */
  async function start(module, memory, startHelper, watchHelper) {
    await Promise.all(Array.from({ length: count - 1 }, async (_, slot) => {
      try {
        enders.push(await startHelper({ module, memory,
            slots: slots.subarray(slot * SLOT_INTS, (slot + 1) * SLOT_INTS) }, watchHelper));
        helpers.push(slot);
      } catch (error) {
        console.warn('The browser engine searches without a helper:', error);
      }
    }));
    return helpers.length + 1;
  }

  /** Ends the helpers, which otherwise wait for threads for as long as the page's worker lives. */
  function end() {
    enders.forEach(end => end?.());
  }

  return { spawn, start, end };
}

// Text in shared memory can't be decoded there
function textAt(memory, ptr, len) {
  return decoder.decode(new Uint8Array(memory.buffer, ptr, len).slice());
}

/** What the engine imports; its rounds and a panic's message go to host. */
function importsOf(module, memory, spawn, host) {
  return {
    env: { memory },
    wasi_snapshot_preview1: wasi(module, memory),
    wasi: { 'thread-spawn': spawn },
    engine: {
      on_round: (ptr, len) => host.onRound(new Uint32Array(memory.buffer, ptr, len).slice()),
      panicked: (ptr, len) => { host.panicMessage = textAt(memory, ptr, len); }
    }
  };
}

/** How to call the engine: bytes and text go in through pass and passText, what it says comes out of output. */
function callsOf(wasm, memory, host) {
  let broken = null;
  const output = () => textAt(memory, wasm.output_ptr(), wasm.output_len());
  /** A copy of the engine's memory that outlives it, outside the shared memory. */
  const copy = (ptr, len) => new Uint8Array(memory.buffer, ptr, len).slice();

  /** Copies bytes into memory the engine frees: its address and length. */
  function pass(data) {
    const ptr = wasm.alloc(data.length);
    new Uint8Array(memory.buffer, ptr, data.length).set(data);
    return [ptr, data.length];
  }

  function call(name, ...args) {
    if (broken) throw new Error(broken);
    let value;
    try {
      value = wasm[name](...args);
    } catch (error) {
      broken = `The browser engine stopped: ${host.panicMessage ?? error}`;
      throw new Error(broken);
    }
    if (value === ERROR) throw new Error(output());
    return value;
  }

  return { call, pass, passText: text => pass(encoder.encode(text)), output, copy };
}

/** The API load answers, on the engine's calls. */
function apiOf({ call, pass, passText, output, copy }, host) {
  return {
    /** Loads an unzipped region file (an Int8Array or Uint8Array) for today (yyyy-mm-dd). */
    load(file, today) {
      const data = new Uint8Array(file.buffer, file.byteOffset, file.byteLength);
      call('load', ...pass(data), ...passText(today));
    },
    /** The same of what `unpack` made of a region's packed file. */
    loadUnpacked(file, today) {
      call('load_unpacked', ...pass(file), ...passText(today));
    },
    /** A copy of the loaded timetable file, unpacked, whichever way it was loaded. */
    file() {
      return copy(call('file_ptr'), call('file_len'));
    },
    /**
     * Each round's newly shown stations go to roundRows as a Uint32Array of its own, seven numbers each: the station's
     * place in stations(), its transfers, its minutes, 1 if its path is only estimated, and how often it is reached
     * like that: on how many days, with how many departures, out of how many days. Answers how many it showed.
     */
    search(startId, maxTransfers, minTransferMins, maxTransferMins, mode, horizon, maxJourneyMins, roundRows) {
      host.onRound = roundRows;
      try {
        return call('search', ...passText(startId), maxTransfers, minTransferMins, maxTransferMins, ...passText(mode),
            ...passText(horizon), maxJourneyMins);
      } finally {
        host.onRound = () => {};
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
  };
}

/** Instantiates a module's bytes on a shared memory of its own, with up to `mostThreads` threads. */
async function instantiate(bytes, mostThreads, { startHelper = startWorker, watchHelper = () => {} }) {
  const wantedThreads = sensibleThreads(mostThreads);
  const helpers = helperThreads(wantedThreads);
  const host = { onRound: () => {}, panicMessage: null };
  const module = await WebAssembly.compile(bytes);
  const memory = new WebAssembly.Memory(
      { initial: INITIAL_MEMORY_PAGES, maximum: MAX_MEMORY_PAGES, shared: true });
  // Before the helpers: the first instance on the memory sets up its data
  const { exports: wasm } = await WebAssembly.instantiate(module, importsOf(module, memory, helpers.spawn, host));
  wasm._initialize();
  const mayHelp = wantedThreads > 1 && takeWholeMemory(wasm, memory);
  const threads = mayHelp ? await helpers.start(module, memory, startHelper, watchHelper) : 1;
  return { wasm, memory, host, threads, helpers };
}

/**
 * Instantiates the engine's bytes; answers `{ exports, threads }`: the engine's calls, and on how many threads it
 * searches.
 * startHelper starts one of thread-worker.js with the data it needs, and fails if that doesn't run. watchHelper gets a
 * MessagePort per helper, for a thread that doesn't search: a message on it says that the helper stopped. The search
 * then never ends, as the calling thread waits for the helper's work, and so this thread can't tell.
 */
export async function load(bytes, options = {}) {
  const { wasm, memory, host, threads, helpers } = await instantiate(bytes, MAX_THREADS, options);
  wasm.use_threads(threads);
  return { threads, exports: apiOf(callsOf(wasm, memory, host), host) };
}

/**
 * The timetable file (a Uint8Array of its own) of a packed file, unpacked with the bytes of unpack.wasm, whose memory
 * and helpers go once it is done. The options are load's. Throws if the file can't be unpacked; damaged bytes may
 * never end instead, so check the file's hash first.
 */
export async function unpack(unpackerBytes, packed, options = {}) {
  const { wasm, memory, host, threads, helpers } = await instantiate(unpackerBytes, MAX_UNPACK_THREADS, options);
  try {
    const { call, pass, copy } = callsOf(wasm, memory, host);
    call('unpack', ...pass(packed), threads);
    return copy(wasm.output_ptr(), wasm.output_len());
  } finally {
    helpers.end();
  }
}

/**
 * The newer timetable file of an older one (both Uint8Arrays) and an update from it, with the bytes of unpack.wasm.
 * Throws for any other file than the one the update was made from. Check the update's hash first, as for unpack.
 */
export async function update(unpackerBytes, older, changes) {
  const { wasm, memory, host } = await instantiate(unpackerBytes, 1, {});
  const { call, pass, copy } = callsOf(wasm, memory, host);
  call('update', ...pass(older), ...pass(changes));
  return copy(wasm.output_ptr(), wasm.output_len());
}

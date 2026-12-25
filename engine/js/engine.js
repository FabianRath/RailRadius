// Loads the browser engine (#273), engine/ built to WebAssembly as search.wasm, and gives it the API the page's
// worker, the build check and the browser bench call: load, search, searchRows, continueSearch, rides, stations and
// snapshot. Strings go into the module's memory as UTF-8 and come back from its output buffer; a call the engine
// refuses throws its message. A panic traps the module, so the engine is then broken and every later call throws.
// scripts/engine.sh copies this file next to search.wasm in frontend/engine/, so a built engine is the pair.

const ERROR = -1;
const encoder = new TextEncoder();
const decoder = new TextDecoder();

/** Instantiates the engine's bytes; answers `{ exports }` with the engine's calls. */
export async function load(bytes) {
  let wasm = null;
  let onRound = () => {};
  let onRoundRows = () => {};
  let panicMessage = null;
  let broken = null;
  const textAt = (ptr, len) => decoder.decode(new Uint8Array(wasm.memory.buffer, ptr, len));
  const { instance } = await WebAssembly.instantiate(bytes, {
    engine: {
      on_round: (ptr, len) => onRound(textAt(ptr, len)),
      on_round_rows: (ptr, len) => onRoundRows(new Uint32Array(wasm.memory.buffer, ptr, len).slice()),
      panicked: (ptr, len) => { panicMessage = textAt(ptr, len); }
    }
  });
  wasm = instance.exports;

  /** Copies bytes into memory the engine frees: its address and length. */
  function pass(data) {
    const ptr = wasm.alloc(data.length);
    new Uint8Array(wasm.memory.buffer, ptr, data.length).set(data);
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

  const searchArguments = (startId, maxTransfers, minTransferMins, maxTransferMins, mode, horizon, maxJourneyMins) =>
    [...passText(startId), maxTransfers, minTransferMins, maxTransferMins, ...passText(mode), ...passText(horizon),
      maxJourneyMins];

  return {
    exports: {
      /** Loads an unzipped region file (an Int8Array, Uint8Array or ArrayBuffer) for today (yyyy-mm-dd). */
      load(file, today) {
        const data = file instanceof ArrayBuffer ? new Uint8Array(file)
          : new Uint8Array(file.buffer, file.byteOffset, file.byteLength);
        call('load', ...pass(data), ...passText(today));
      },
      /** Each round's newly shown stations go to roundStations as JSON; answers how many it showed. */
      search(startId, maxTransfers, minTransferMins, maxTransferMins, mode, horizon, maxJourneyMins,
             roundStations) {
        onRound = roundStations;
        try {
          return call('search', ...searchArguments(startId, maxTransfers, minTransferMins, maxTransferMins, mode,
              horizon, maxJourneyMins));
        } finally {
          onRound = () => {};
        }
      },
      /**
       * The same search, but each round's stations go to roundRows as a Uint32Array of its own, four numbers each: the
       * station's place in stations(), its transfers, its minutes, and 1 if its path is only estimated.
       */
      searchRows(startId, maxTransfers, minTransferMins, maxTransferMins, mode, horizon, maxJourneyMins, roundRows) {
        onRoundRows = roundRows;
        try {
          return call('search_rows', ...searchArguments(startId, maxTransfers, minTransferMins, maxTransferMins, mode,
              horizon, maxJourneyMins));
        } finally {
          onRoundRows = () => {};
        }
      },
      /** Runs one more round of the last search: true while rounds are left. */
      continueSearch() {
        return call('continue_search') === 1;
      },
      rides(stationId) {
        call('rides', ...passText(stationId));
        return output();
      },
      /** The loaded region's stations as JSON, in the order searchRows numbers them. */
      stations() {
        call('stations');
        return output();
      },
      snapshot(sameResult, mode, horizon) {
        call('snapshot', sameResult ? 1 : 0, ...passText(mode), ...passText(horizon));
        return output();
      }
    }
  };
}

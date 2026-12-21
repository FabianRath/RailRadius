// Times the prototype compiled to WebAssembly in Node: Rust (proto-rs-wasm) or TeaVM (proto-teavm).
// node bench-wasm.mjs <rust|teavm> <wasm file> <flat dir> <starts file> <reps> [maxTransfers]
import { readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { performance } from "node:perf_hooks";
import { pathToFileURL } from "node:url";

const [kind, wasmFile, dir, startsFile, repsArg, maxArg] = process.argv.slice(2);
const reps = Number(repsArg);
const maxT = Number(maxArg ?? 5);
const flat = readFileSync(join(dir, "flat.bin"));
const ids = readFileSync(join(dir, "stations.txt"), "utf8").split(/\r?\n/);
const index = new Map(ids.map((id, i) => [id, i]));
const starts = readFileSync(startsFile, "utf8").split(/\r?\n/).filter(Boolean);
let search;
const t0 = performance.now();
if (kind === "rust") {
  const { instance } = await WebAssembly.instantiate(readFileSync(wasmFile), {});
  const ex = instance.exports;
  const ptr = ex.alloc(flat.length);
  new Uint8Array(ex.memory.buffer, ptr, flat.length).set(flat);
  ex.load(ptr, flat.length);
  search = (s) => ex.search(s, maxT);
} else {
  const runtime = join(resolve(dirname(wasmFile)), "..", "runtime", "org", "teavm", "backend", "wasm", "wasm-gc-module-runtime.js");
  const { load } = await import(pathToFileURL(runtime).href);
  const ex = (await load(resolve(wasmFile))).exports;
  ex.load(new Int8Array(flat.buffer, flat.byteOffset, flat.length));
  search = (s) => ex.search(s, maxT);
}
console.error(`load ms ${Math.round(performance.now() - t0)}`);
const best = starts.map(() => Infinity);
for (let r = 0; r < reps; r++) {
  starts.forEach((id, i) => {
    const s = performance.now();
    const n = search(index.get(id));
    const ms = performance.now() - s;
    best[i] = Math.min(best[i], ms);
    if (r === 0) console.error(`${id} ms ${ms.toFixed(1)} stations ${n}`);
  });
}
const b = [...best].sort((x, y) => x - y);
const sum = b.reduce((x, y) => x + y, 0);
console.log(`${kind} p50 ${b[Math.floor(b.length / 2)].toFixed(1)} p95 ${b[Math.ceil(b.length * 0.95) - 1].toFixed(1)} sum ${sum.toFixed(1)} rss MB ${Math.round(process.memoryUsage().rss / 1e6)}`);

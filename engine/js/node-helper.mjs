// A helper of the browser engine under Node, where the build check and the browser bench run it: what engine.js starts
// as a Web Worker in the browser. Not part of the page.
import { Worker, isMainThread, parentPort, workerData } from 'node:worker_threads';
import { pathToFileURL } from 'node:url';
import { join } from 'node:path';
import { writeSync } from 'node:fs';

/** The startHelper for engine.js's load, for an engine in this directory (frontend/engine/). */
export function startNodeHelper(engineDir) {
  return async data => {
    const helper = new Worker(new URL(import.meta.url), { workerData: { ...data, engineDir } });
    await new Promise((resolve, reject) => {
      helper.once('message', resolve);
      helper.once('error', reject);
    });
    // It waits for threads until the process ends
    helper.unref();
    return () => helper.terminate();
  };
}

if (!isMainThread && workerData?.engineDir) {
  const { runThreads } = await import(pathToFileURL(join(workerData.engineDir, 'thread-worker.js')).href);
  runThreads(workerData, () => parentPort.postMessage('ready'), error => {
    // The main thread waits for this one and never hears of it, so the whole process has to end
    writeSync(2, `A helper of the browser engine stopped: ${error.stack}\n`);
    process.kill(process.pid, 'SIGKILL');
  });
}

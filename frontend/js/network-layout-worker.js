// Runs one layout of the admin network graph off the page's thread: posts its progress now and then, and the
// positions once, when it has settled, so the page never shows stations still moving.
import { createLayout, isSettled, layoutProgress, stepLayout } from './network-layout.js';

const PROGRESS_INTERVAL_MS = 200;

self.onmessage = ({ data }) => {
    const layout = createLayout(data.nodeCount, data.edges, data.startAlpha);
    let posted = performance.now();
    while (!isSettled(layout)) {
        stepLayout(layout);
        if (performance.now() - posted < PROGRESS_INTERVAL_MS) continue;
        self.postMessage({ progress: layoutProgress(layout) });
        posted = performance.now();
    }
    const positions = new Float32Array(2 * layout.nodeCount);
    for (let node = 0; node < layout.nodeCount; node++) {
        positions[2 * node] = layout.x[node];
        positions[2 * node + 1] = layout.y[node];
    }
    self.postMessage({ positions }, [positions.buffer]);
};

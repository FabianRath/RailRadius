// Runs the admin network graph's layout off the page's thread and posts the positions about once per frame.
import { createLayout, isSettled, pinNode, releaseNode, stepLayout } from './network-layout.js';

const POST_INTERVAL_MS = 16;

let layout = null;
let running = false;

self.onmessage = ({ data }) => {
    if (data.type === 'start') layout = createLayout(data.nodeCount, data.edges, data.startAlpha);
    if (data.type === 'pin') pinNode(layout, data.node, data.x, data.y);
    if (data.type === 'release') releaseNode(layout);
    if (!running) {
        running = true;
        setTimeout(runBatch);
    }
};

function runBatch() {
    const started = performance.now();
    do {
        stepLayout(layout);
    } while (!isSettled(layout) && performance.now() - started < POST_INTERVAL_MS);
    const positions = new Float32Array(2 * layout.nodeCount);
    for (let node = 0; node < layout.nodeCount; node++) {
        positions[2 * node] = layout.x[node];
        positions[2 * node + 1] = layout.y[node];
    }
    const settled = isSettled(layout);
    self.postMessage({ positions, settled }, [positions.buffer]);
    running = !settled;
    if (running) setTimeout(runBatch);
}

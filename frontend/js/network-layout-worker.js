// Runs one layout of the graph page's graph off the page's thread and posts the positions once, when it has settled,
// so the page never shows stations still moving.
import { createLayout, isSettled, stepLayout } from './network-layout.js';

self.onmessage = ({ data }) => {
    const layout = createLayout(data.nodeCount, data.edges);
    while (!isSettled(layout)) stepLayout(layout);
    const positions = new Float32Array(2 * layout.nodeCount);
    for (let node = 0; node < layout.nodeCount; node++) {
        positions[2 * node] = layout.x[node];
        positions[2 * node + 1] = layout.y[node];
    }
    self.postMessage({ positions }, [positions.buffer]);
};

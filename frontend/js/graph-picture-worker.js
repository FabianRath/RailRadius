// Draws the graph page's whole network off the main thread (#538), so that a swipe never waits for it. It gets the
// part once and then views, each answered with a picture.
import { drawPart } from './network-graph-canvas.js';

const canvas = new OffscreenCanvas(1, 1);
const context = canvas.getContext('2d');
let part = null;

self.onmessage = ({ data }) => {
    if (data.part) {
        part = data.part;
        return;
    }
    const { view, width, height, ratio, hovered } = data;
    // Also clears it
    canvas.width = Math.round(width * ratio);
    canvas.height = Math.round(height * ratio);
    context.setTransform(ratio, 0, 0, ratio, 0, 0);
    drawPart(context, { width, height }, { ...part, view }, hovered);
    const bitmap = canvas.transferToImageBitmap();
    self.postMessage({ bitmap, view, width, height }, [bitmap]);
};

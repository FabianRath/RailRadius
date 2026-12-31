// The gestures on the graph page's canvas (#466): a drag pans, the wheel or two fingers zoom, a click or tap picks a
// station and a mouse hovers one.
import { pinchedView } from './graph-page-rules.js';
import { nodeAt } from './network-graph-canvas.js';
import { zoomAt } from './network-graph-rules.js';

const WHEEL_ZOOM = 1.2;
const MIN_SCALE = 0.005;
const MAX_SCALE = 20;
// A press that moves less than this is a tap or click, which picks the station under it
const TAP_DISTANCE_PX = 6;
// A finger hits less exactly than a mouse
const MOUSE_HIT_PX = 8;
const TOUCH_HIT_PX = 22;

/**
 * `part()` answers the part on the canvas, whose view the gestures move, or null; `moved(held)` follows each move
 * (`held` while a finger or button is down, and once more, not held, as the last lifts),
 * `tap(partNode)` a click or tap on a station and `hover(partNode)` the mouse (-1 for none).
 */
export function initGraphGestures(canvas, { part, moved, tap, hover }) {
    // The pressed pointers' places by id: one pans or taps, two pinch
    const pointers = new Map();
    let press = null;

    function canvasPoint(event) {
        const { left, top } = canvas.getBoundingClientRect();
        return { x: event.clientX - left, y: event.clientY - top };
    }

    function stationAt(event) {
        return nodeAt(part(), canvasPoint(event), event.pointerType === 'touch' ? TOUCH_HIT_PX : MOUSE_HIT_PX);
    }

    function startPointer(event) {
        if (event.button !== 0 || !part()?.view) return;
        canvas.setPointerCapture(event.pointerId);
        const point = canvasPoint(event);
        pointers.set(event.pointerId, point);
        // A second finger makes it a pinch: neither finger taps then
        press = pointers.size === 1 ? { part: part(), node: stationAt(event), start: point, moved: false } : null;
    }

    function movePointer(event) {
        const shown = part();
        if (!shown?.view) return;
        if (!pointers.has(event.pointerId)) {
            if (event.pointerType === 'mouse') hover(stationAt(event));
            return;
        }
        const point = canvasPoint(event);
        if (press && !press.moved
            && Math.hypot(point.x - press.start.x, point.y - press.start.y) < TAP_DISTANCE_PX) return;
        if (press) press.moved = true;
        canvas.classList.add('is-panning');
        const before = [...pointers.values()].slice(0, 2);
        const previous = pointers.get(event.pointerId);
        pointers.set(event.pointerId, point);
        if (before.length === 2) {
            const after = [...pointers.values()].slice(0, 2);
            shown.view = pinchedView(shown.view, before, after, MIN_SCALE, MAX_SCALE);
        } else {
            shown.view.offsetX += point.x - previous.x;
            shown.view.offsetY += point.y - previous.y;
        }
        moved(true);
    }

    function endPointer(event) {
        pointers.delete(event.pointerId);
        if (pointers.size === 0 && canvas.classList.contains('is-panning')) {
            canvas.classList.remove('is-panning');
            moved(false);
        }
        // The station pressed is one of another part if the next one came meanwhile
        const tapped = event.type === 'pointerup' && press && !press.moved && press.part === part();
        const node = tapped ? press.node : -1;
        press = null;
        if (node >= 0) tap(node);
    }

    function zoomAtPointer(event) {
        const shown = part();
        if (!shown?.view) return;
        event.preventDefault();
        const { x, y } = canvasPoint(event);
        shown.view = zoomAt(shown.view, x, y, event.deltaY < 0 ? WHEEL_ZOOM : 1 / WHEEL_ZOOM, MIN_SCALE, MAX_SCALE);
        moved(false);
    }

    canvas.addEventListener('pointerdown', startPointer);
    canvas.addEventListener('pointermove', movePointer);
    canvas.addEventListener('pointerup', endPointer);
    canvas.addEventListener('pointercancel', endPointer);
    canvas.addEventListener('pointerleave', () => hover(-1));
    canvas.addEventListener('wheel', zoomAtPointer, { passive: false });
}

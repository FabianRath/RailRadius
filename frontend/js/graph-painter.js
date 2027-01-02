// Schedules the graph page's drawings, one a frame. The whole network takes too long to draw at each move (#489), so a
// worker draws it, with a margin around the canvas, and the page moves its last picture and draws the names (#538).
// Where no worker can draw on a canvas, the picture of the last drawing is moved and scaled instead, and the network
// drawn anew once it rests.
import { ledView, movedPicture, needsPicture, pictureMargin, pictureRatio } from './network-graph-rules.js';

// Without the worker, the network is drawn anew once it has rested this long, with no finger or button down
const SETTLE_MS = 200;

/**
 * `draw()` paints the shown part with its names on the cleared canvas, `view()` answers its view (null without one),
 * `size()` the canvas's size and `hovered()` the station a mouse is on (-1 for none). `whole()` answers the part if it
 * is the whole network, else null, `colouredPart()` it as a worker takes it, with its colours, and `names()` places its
 * names and answers a function that draws them at the view of that moment.
 */
export function createPainter(canvas, context, { draw, view, size, hovered, whole, colouredPart, names }) {
    // Without the worker: the picture of the canvas, and its view, which there is only while the network moves
    const snapshot = document.createElement('canvas');
    let snapshotView = null;
    let drawnView = null;
    let settling = 0;
    let offThread = typeof OffscreenCanvas !== 'undefined';
    // The worker drawing the whole network, its last picture, and the names placed at the last rest
    let remote = null;
    let pending = false;
    let anew = false;
    let held = false;

    function paint() {
        pending = false;
        const part = whole();
        // A worker draws one part only, so a picture of another one never shows
        if (remote && remote.part !== part) forget();
        context.clearRect(0, 0, size().width, size().height);
        if (!view()) return;
        if (part && offThread) {
            paintRemote(part);
        } else if (anew || !snapshotView) {
            snapshotView = null;
            draw();
            drawnView = { ...view() };
        } else {
            drawMoved(snapshot, snapshotView, size());
        }
        anew = false;
    }

    function drawMoved(image, from, imageSize) {
        const moved = movedPicture(from, view(), imageSize);
        context.drawImage(image, moved.x, moved.y, moved.width, moved.height);
    }

    function paintRemote(part) {
        remote ??= startRemote(part);
        const { picture } = remote;
        if (picture) drawMoved(picture.bitmap, picture.view, picture);
        askForPicture();
        // Placing names takes a while, so they move with their stations until the network rests
        if (!remote.drawNames || anew && !held) remote.drawNames = names();
        remote.drawNames();
    }

    function startRemote(part) {
        const worker = new Worker(new URL('./graph-picture-worker.js', import.meta.url), { type: 'module' });
        const started = { part, worker, picture: null, asked: null, busy: false, drawNames: null };
        worker.onmessage = ({ data }) => {
            started.picture?.bitmap.close();
            started.picture = data;
            started.busy = false;
            schedule();
        };
        worker.onerror = event => {
            console.warn('Cannot draw off the main thread:', event.message);
            offThread = false;
            forget();
            redraw();
        };
        worker.postMessage({ part: colouredPart() });
        return started;
    }

    /** One picture at a time, so the worker always draws the newest view. */
    function askForPicture() {
        if (remote.busy) return;
        const margin = pictureMargin(size(), window.devicePixelRatio || 1);
        const now = { view: view(), hovered: hovered(), ...size() };
        if (!needsPicture(remote.asked, now, margin, held)) return;
        const drawn = held && remote.asked ? ledView(now.view, remote.asked.view, margin) : now.view;
        // The view as it is now, and whether the picture is drawn ahead of it
        remote.asked = { ...now, view: { ...now.view }, led: drawn !== now.view };
        remote.busy = true;
        const width = now.width + 2 * margin;
        const height = now.height + 2 * margin;
        remote.worker.postMessage({
            view: { ...drawn, offsetX: drawn.offsetX + margin, offsetY: drawn.offsetY + margin }, width, height,
            ratio: pictureRatio(width, height, window.devicePixelRatio || 1), hovered: now.hovered,
        });
    }

    function forget() {
        if (!remote) return;
        remote.worker.terminate();
        remote.picture?.bitmap.close();
        remote = null;
    }

    function schedule() {
        if (pending) return;
        pending = true;
        requestAnimationFrame(paint);
    }

    function redraw() {
        anew = true;
        schedule();
    }

    /** The view moved; `stillHeld` while a finger or button still moves it. */
    function follow(stillHeld) {
        held = stillHeld;
        if (offThread) {
            if (!held) anew = true;
            schedule();
        } else if (!drawnView) {
            redraw();
        } else {
            moveSnapshot();
        }
    }

    function moveSnapshot() {
        if (!snapshotView) {
            snapshot.width = canvas.width;
            snapshot.height = canvas.height;
            snapshot.getContext('2d').drawImage(canvas, 0, 0);
            snapshotView = drawnView;
        }
        clearTimeout(settling);
        if (!held) settling = setTimeout(redraw, SETTLE_MS);
        schedule();
    }

    /** Draws anew in other colours. */
    function restyle() {
        forget();
        redraw();
    }

    return { redraw, follow, restyle };
}

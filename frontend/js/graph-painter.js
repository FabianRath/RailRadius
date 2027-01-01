// Schedules the graph page's drawings, one a frame. While the whole network is panned or zoomed, the picture of its
// last drawing is moved and scaled instead (#489): drawing it anew takes a phone too long, also without its links.
// Under it lies a second picture, of the whole network as fitted, which fills what that one leaves free (#538).
import { DIMMED_ALPHA } from './network-graph-canvas.js';
import { backdropServes, movedPicture } from './network-graph-rules.js';

// The network is drawn anew once it has rested this long, with no finger or button down
const SETTLE_MS = 200;

/**
 * `draw(target, size, view, hoveredNode)` paints the shown part's links and stations on a cleared canvas of `size` and
 * answers a function that names them there. `view()` answers the part's view (null without one), `hovered()` the
 * station a mouse is on (-1 for none), `size()` the canvas's size, `whole()` the part if it is the whole network, else
 * null, and `fitted()` its view with all of it in the canvas.
 */
export function createPainter(canvas, context, { draw, view, hovered, size, whole, fitted }) {
    const picture = document.createElement('canvas');
    // The whole network without names, and what it was drawn from
    const backdrop = document.createElement('canvas');
    let kept = null;
    let keeping = 0;
    let pending = false;
    let anew = false;
    // The views of the last drawing and of the picture, which there is only while the network moves
    let drawnView = null;
    // Whether a station the mouse is on dimmed all others in that drawing
    let drawnDimmed = false;
    let pictureView = null;
    let settling = 0;

    function paint() {
        pending = false;
        const { width, height } = size();
        context.clearRect(0, 0, width, height);
        if (anew || !pictureView) {
            anew = false;
            paintAnew();
            return;
        }
        if (kept && kept.of === whole()) drawAround(movedPicture(pictureView, view(), size()));
        drawMoved(picture, pictureView, size());
    }

    /** The backdrop outside `hole` only: links are half transparent, so one picture over the other looks darker. */
    function drawAround(hole) {
        context.save();
        context.beginPath();
        context.rect(0, 0, size().width, size().height);
        context.rect(hole.x, hole.y, hole.width, hole.height);
        context.clip('evenodd');
        // As dim as the picture inside
        context.globalAlpha = drawnDimmed ? DIMMED_ALPHA : 1;
        drawMoved(backdrop, kept.view, kept.size);
        context.restore();
    }

    function drawMoved(image, from, imageSize) {
        const moved = movedPicture(from, view(), imageSize);
        context.drawImage(image, moved.x, moved.y, moved.width, moved.height);
    }

    function paintAnew() {
        pictureView = null;
        clearTimeout(keeping);
        drawnView = view() && { ...view() };
        const part = whole();
        const fit = part && fitted();
        if (kept && !(part && backdropServes(kept, part, fit.scale))) forget();
        if (!drawnView) return;
        drawnDimmed = hovered() >= 0;
        draw(context, size(), drawnView, hovered())();
        // Later, so that the view is there first
        if (part && !kept) keeping = setTimeout(() => drawBackdrop(part, fit), SETTLE_MS);
    }

    /**
     * Draws the backdrop with a station or link as small as a device pixel allows, as it is mostly seen enlarged, when
     * zoomed in: drawn as the canvas is, the dense parts would turn into blots.
     */
    function drawBackdrop(part, fit) {
        const { width, height } = canvas;
        const ratio = width / size().width;
        backdrop.width = width;
        backdrop.height = height;
        const view = { ...fit, scale: fit.scale * ratio, offsetX: fit.offsetX * ratio, offsetY: fit.offsetY * ratio };
        draw(backdrop.getContext('2d'), { width, height }, view, -1);
        kept = { of: part, view, size: { width, height }, fitScale: fit.scale };
    }

    function forget() {
        kept = null;
        // Frees its memory
        backdrop.width = 0;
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

    /** The view moved, as far as a picture can follow; `held` while a finger or button still moves it. */
    function follow(held) {
        if (!drawnView) {
            redraw();
            return;
        }
        if (!pictureView) {
            picture.width = canvas.width;
            picture.height = canvas.height;
            picture.getContext('2d').drawImage(canvas, 0, 0);
            pictureView = drawnView;
        }
        clearTimeout(settling);
        clearTimeout(keeping);
        if (!held) settling = setTimeout(redraw, SETTLE_MS);
        schedule();
    }

    /** Draws anew in other colours, which the backdrop has to follow. */
    function restyle() {
        forget();
        redraw();
    }

    return { redraw, follow, restyle };
}

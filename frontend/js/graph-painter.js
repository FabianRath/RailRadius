// Schedules the graph page's drawings, one a frame. While the whole network is panned or zoomed, the picture of its
// last drawing is moved and scaled instead (#489): drawing it anew takes a phone too long, also without its links.
import { movedPicture } from './network-graph-rules.js';

// The network is drawn anew once it has rested this long, with no finger or button down
const SETTLE_MS = 200;

/**
 * `draw()` paints the shown part on the cleared canvas, `view()` answers its view (null without one) and `size()` the
 * canvas's size.
 */
export function createPainter(canvas, context, { draw, view, size }) {
    const picture = document.createElement('canvas');
    let pending = false;
    let anew = false;
    // The views of the last drawing and of the picture, which there is only while the network moves
    let drawnView = null;
    let pictureView = null;
    let settling = 0;

    function paint() {
        pending = false;
        const { width, height } = size();
        context.clearRect(0, 0, width, height);
        if (anew || !pictureView) {
            anew = false;
            pictureView = null;
            draw();
            drawnView = view() && { ...view() };
            return;
        }
        const moved = movedPicture(pictureView, view(), { width, height });
        context.drawImage(picture, moved.x, moved.y, moved.width, moved.height);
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
        if (!held) settling = setTimeout(redraw, SETTLE_MS);
        schedule();
    }

    return { redraw, follow };
}

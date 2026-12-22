import { test } from 'node:test';
import assert from 'node:assert/strict';
import { TOOLTIP_GAP_PX, tooltipPosition, VIEWPORT_MARGIN_PX } from '../js/tooltip-rules.js';

const VIEWPORT = { width: 1000, height: 800 };
const TOOLTIP = { width: 200, height: 40 };

function anchor(left, top, width = 100, height = 20) {
    return { left, top, right: left + width, bottom: top + height };
}

test('the tooltip is centred under its anchor', () => {
    assert.deepEqual(tooltipPosition(anchor(400, 100), TOOLTIP, VIEWPORT),
        { left: 350, top: 120 + TOOLTIP_GAP_PX });
});

test('without room below, the tooltip goes above its anchor', () => {
    assert.deepEqual(tooltipPosition(anchor(400, 760), TOOLTIP, VIEWPORT),
        { left: 350, top: 760 - TOOLTIP_GAP_PX - TOOLTIP.height });
});

test('the tooltip moves sideways to stay inside the viewport', () => {
    assert.equal(tooltipPosition(anchor(0, 100, 40), TOOLTIP, VIEWPORT).left, VIEWPORT_MARGIN_PX);
    assert.equal(tooltipPosition(anchor(960, 100, 40), TOOLTIP, VIEWPORT).left,
        VIEWPORT.width - VIEWPORT_MARGIN_PX - TOOLTIP.width);
});

test('with room neither below nor above, the tooltip stays below, moved up into the viewport', () => {
    const tall = { width: 200, height: 500 };
    assert.deepEqual(tooltipPosition(anchor(400, 300, 100, 100), tall, VIEWPORT),
        { left: 350, top: VIEWPORT.height - VIEWPORT_MARGIN_PX - tall.height });
});

test('a tooltip larger than the viewport keeps its corner at the margin', () => {
    const huge = { width: 1200, height: 900 };
    assert.deepEqual(tooltipPosition(anchor(400, 100), huge, VIEWPORT),
        { left: VIEWPORT_MARGIN_PX, top: VIEWPORT_MARGIN_PX });
});

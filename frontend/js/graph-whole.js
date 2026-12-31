// The graph page's button for the whole network (#489), offered where the server has positions laid out ahead (#488),
// and those positions.
import { fetchGraphLayout, hasGraphLayout } from './api.js';
import { layoutPositions } from './graph-page-rules.js';

const button = document.getElementById('graphWhole');

let positions = null;

/** Shows the button, which calls `pressed`, if there are positions; asks for that without loading them. */
export async function initWholeButton(pressed) {
    button.addEventListener('click', pressed);
    try {
        button.hidden = !await hasGraphLayout();
    } catch (error) {
        console.warn('Cannot tell whether the whole network is offered:', error);
    }
}

/**
 * The positions of the network's stations, loaded once; null if the server's belong to other timetables than the
 * page's graph.
 */
export async function wholePositions({ version, stations }) {
    positions ??= layoutPositions(await fetchGraphLayout(), version, stations.length);
    return positions;
}

// The first-visit hint under the From field: what to fill in and what the map then shows. Once dismissed, it stays
// hidden in this browser.
import { readStored, store } from './util.js';

const DISMISSED_KEY = 'railradius.introHintDismissed';

export function initIntroHint() {
    const firstVisit = readStored(DISMISSED_KEY) === null;
    document.getElementById('introHint').hidden = !firstVisit;
    document.getElementById('introHintClose').addEventListener('click', dismissIntroHint);
    // Only with a mouse: on touch screens focusing would open the keyboard over the map
    if (firstVisit && matchMedia('(pointer: fine)').matches) document.getElementById('searchInput').focus();
}

/** Closed by its button or by the first search: either way the user no longer needs it. */
export function dismissIntroHint() {
    document.getElementById('introHint').hidden = true;
    store(DISMISSED_KEY, 'true');
}

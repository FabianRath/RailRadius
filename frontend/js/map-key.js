// The map's key (#247): the dashed line of the rail lines without timetable, shown only while one is in view.
import { onUntimedLinesShown } from './map.js';

export function initMapKey() {
    const key = document.getElementById('mapKey');
    onUntimedLinesShown(shown => { key.hidden = !shown; });
}

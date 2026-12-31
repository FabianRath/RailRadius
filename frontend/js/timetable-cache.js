// The unpacked timetable files this browser keeps for later visits, one per region, so that a visit loads only what
// changed since (#486). In the Cache API, which the site's data is cleared with. A browser that refuses storage (a
// private window, a full disk) loads the timetable again.
import { contentVersionOf } from './engine-rules.js';

const CACHE_NAME = 'railradius-timetables';
// Of the server's version, which names the quick file, and of the kept bytes, so that damaged ones are never used
const VERSION_HEADER = 'x-timetable-version';
const HASH_HEADER = 'x-content-hash';

function addressOf(region) {
    return `/kept-timetable/${encodeURIComponent(region)}`;
}

/** The region's kept file as { version, file }; null if none is kept, or it is not what was kept. */
export async function keptTimetable(region) {
    try {
        const kept = await (await caches.open(CACHE_NAME)).match(addressOf(region));
        if (!kept) return null;
        const file = new Uint8Array(await kept.arrayBuffer());
        if (await contentVersionOf(file) !== kept.headers.get(HASH_HEADER)) return null;
        return { version: kept.headers.get(VERSION_HEADER), file };
    } catch (error) {
        console.warn('No timetable kept:', error);
        return null;
    }
}

/** Keeps the file in place of the region's one before. */
export async function keepTimetable(region, version, file) {
    try {
        const headers = { [VERSION_HEADER]: version, [HASH_HEADER]: await contentVersionOf(file) };
        await (await caches.open(CACHE_NAME)).put(addressOf(region), new Response(file, { headers }));
    } catch (error) {
        console.warn('Could not keep the timetable:', error);
    }
}

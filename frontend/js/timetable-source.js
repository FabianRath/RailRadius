// Where the unpacked timetable comes from without its quick file (#486): the file kept at an earlier visit, or that
// file and the update from its version.
import { contentVersionOf, versionOfPath } from './engine-rules.js';

/**
 * The region's unpacked timetable as { file, how }, how being 'kept' or 'updated'; null where only the quick file is
 * left. `timetable` is the region of /api/browser-data, `mayUpdate` whether an update may be tried, `io` what it works
 * with: kept(region) as timetable-cache's, fetchBytes(path, init), update(file, changes), which fails on anything but
 * what the server made, `changes` being the update's bytes still under way, and updating(isUnderWay), told before and
 * after the update is tried.
 */
export async function takeTimetable({ region, version, updates }, mayUpdate, io) {
    const kept = await io.kept(region);
    if (kept?.version === version) return { file: kept.file, how: 'kept' };
    const update = mayUpdate && kept && updates?.find(listed => listed.from === kept.version);
    if (!update) return null;
    io.updating(true);
    try {
        return { file: await io.update(kept.file, fetchChecked(update.path, io)), how: 'updated' };
    } catch (error) {
        console.warn('The update of the timetable did not apply, loading it whole:', error);
        return null;
    } finally {
        io.updating(false);
    }
}

/**
 * A file whose path ends in its content version, checked against it before anything reads it: damaged bytes may keep
 * the engine going for long. A damaged one is asked for once more, past the HTTP cache.
 */
async function fetchChecked(path, io) {
    for (const cache of ['default', 'reload']) {
        const file = new Uint8Array(await io.fetchBytes(path, { cache }));
        if (await contentVersionOf(file) === versionOfPath(path)) return file;
        console.warn('A damaged file:', path);
    }
    throw new Error(`Damaged: ${path}`);
}

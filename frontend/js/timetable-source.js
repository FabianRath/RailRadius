// Where the unpacked timetable comes from without its quick file (#486): the file kept at an earlier visit, or that
// file and the update from its version. A page asked for the packed file takes that one before the quick file.
import { contentVersionOf, versionOfPath } from './engine-rules.js';

/**
 * The region's unpacked timetable as { file, how }, how being 'kept', 'updated' or 'packed'; null where only the quick
 * file is left. `timetable` is the region of /api/browser-data, `ways` what may be tried beside the kept file
 * ({ update, packed }), `io` what it works with: kept(region) as timetable-cache's, fetchBytes(path, init),
 * unpack(packed) and update(file, changes), which fail on anything but what the server made, `changes` being the
 * update's bytes still under way, and updating(isUnderWay), told before and after the update is tried.
 */
export async function takeTimetable({ region, version, packed }, ways, io) {
    const kept = await io.kept(region);
    if (kept?.version === version) return { file: kept.file, how: 'kept' };
    const update = ways.update && kept && packed?.updates?.find(listed => listed.from === kept.version);
    if (update) {
        io.updating(true);
        try {
            return { file: await io.update(kept.file, fetchChecked(update.path, io)), how: 'updated' };
        } catch (error) {
            console.warn('The update of the timetable did not apply, loading it whole:', error);
        } finally {
            io.updating(false);
        }
    }
    if (!ways.packed || !packed) return null;
    return { file: await io.unpack(await fetchChecked(packed.path, io)), how: 'packed' };
}

/**
 * A file whose path ends in its content version, checked against it before anything reads it: damaged bytes may keep
 * the unpacker going for long. A damaged one is asked for once more, past the HTTP cache.
 */
async function fetchChecked(path, io) {
    for (const cache of ['default', 'reload']) {
        const file = new Uint8Array(await io.fetchBytes(path, { cache }));
        if (await contentVersionOf(file) === versionOfPath(path)) return file;
        console.warn('A damaged file:', path);
    }
    throw new Error(`Damaged: ${path}`);
}

// Where the timetable of a page that takes the packed file comes from (#486): the file kept at an earlier visit, that
// file and the update from its version, or the region's packed file. Whatever fails here, the worker then takes the
// quick file.
import { contentVersionOf, versionOfPath } from './engine-rules.js';

/**
 * The region's unpacked timetable as { file, how }, how being 'kept', 'updated' or 'packed'. `timetable` is the
 * region's { region, version, packed } of /api/browser-data, `io` what it works with: kept(region) and
 * keep(region, version, file) as timetable-cache's, fetchBytes(path, init), and unpack(packed) and
 * update(file, update), which fail on anything but what the server made.
 */
export async function takeTimetable({ region, version, packed }, io) {
    const kept = await io.kept(region);
    if (kept?.version === version) return { file: kept.file, how: 'kept' };
    if (!packed) throw new Error('No packed file of this region yet');
    let file = null;
    let how = 'updated';
    const update = kept && packed.updates?.find(listed => listed.from === kept.version);
    if (update) {
        try {
            file = await io.update(kept.file, await fetchChecked(update.path, io));
        } catch (error) {
            console.warn('The update of the timetable did not apply, loading it whole:', error);
        }
    }
    if (!file) {
        file = await io.unpack(await fetchChecked(packed.path, io));
        how = 'packed';
    }
    await io.keep(region, version, file);
    return { file, how };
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

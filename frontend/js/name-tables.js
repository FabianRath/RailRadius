// The tables of the names by area (#481) as far as they are unpacked, in the worker: a region's blocks, the places
// known by number, and the numbered answer being read. One NameTables per version of the files, as each numbers the
// stations anew.
import { cellOfBlock, FIRST_CELL_BLOCK, gridOf, HUB_BLOCK, hubsOf, NEXT_BLOCK } from './label-grid.js';
import { NumberedAnswer } from './numbered-answer.js';
import { Box, cellBox, partsOf, Table } from './station-table.js';
import { unsealed } from './table-coder.js';

export class NameTables {
    // Region -> { table, grid, firstNumbers }, once its hubs and next zooms are unpacked
    regions = new Map();
    // Region -> { places: number -> { latitude, longitude }, blocks: those whose places are all there }
    known = new Map();
    answer = null;

    /**
     * Unpacks a region's hubs file (parsed) and the file of its next zooms: the stations of both by number, each
     * block's first number and the end, and the blocks whose places are now known.
     */
    start(region, hubsFile, nextBytes) {
        const hubs = hubsOf(hubsFile);
        const [head, places, texts] = partsOf(unsealed(nextBytes));
        const { bounds } = hubsFile;
        const grid = gridOf(bounds);
        const table = new Table();
        table.coder.start(head);
        table.readAlphabet();
        const [nextCount] = table.readNumbers(1);
        const counts = table.readNumbers(grid.across * grid.up * 2);
        table.learn(hubs, HUB_BLOCK);
        const next = table.unpack(places, texts, nextCount, new Box(bounds), NEXT_BLOCK)
            .map((station, i) => ({ number: hubs.length + i, ...station }));
        const firstNumbers = [0, hubs.length, hubs.length + nextCount];
        counts.forEach(count => firstNumbers.push(firstNumbers.at(-1) + count));
        this.regions.set(region, { table, grid, firstNumbers });
        const stations = [...hubs, ...next];
        return { stations, firstNumbers, grid, known: this.remember(region, [HUB_BLOCK, NEXT_BLOCK], stations) };
    }

    /** The stations of a cell's block by number, once its region has started. */
    unpack(region, block, bytes) {
        const { table, grid, firstNumbers } = this.regions.get(region);
        const [places, texts] = partsOf(unsealed(bytes));
        const { cell, half } = cellOfBlock(block);
        const first = firstNumbers[block];
        const stations = table.branch()
            .unpack(places, texts, firstNumbers[block + 1] - first, cellBox(grid, cell), FIRST_CELL_BLOCK + half)
            .map((station, i) => ({ number: first + i, ...station }));
        return { stations, known: this.remember(region, [block], stations) };
    }

    /**
     * The stations of a numbered answer's event ({ table, packed, transfers }), in the events' order, and the blocks
     * whose places are now known. table comes with a search's first packed event; told is what that search's request
     * told (numberedRequest), which counts, not what files that came meanwhile have brought.
     */
    readAnswer({ table, packed, transfers }, told, timed) {
        if (table) {
            const { places } = this.knownOf(table.region);
            const heeded = told.version === table.version && told.region === table.region ? told.blocks : [];
            const reader = new NumberedAnswer({ bounds: table.bounds, timed, places, known: new Set(heeded) });
            this.answer = { region: table.region, reader };
        }
        const { region, reader } = this.answer;
        const bytes = Uint8Array.from(atob(packed), letter => letter.charCodeAt(0));
        const stations = reader.read(unsealed(bytes), transfers);
        return { stations, known: this.remember(region, reader.known, []) };
    }

    knownOf(region) {
        if (!this.known.has(region)) this.known.set(region, { places: new Map(), blocks: new Set() });
        return this.known.get(region);
    }

    remember(region, blocks, stations) {
        const known = this.knownOf(region);
        stations.forEach(({ number, latitude, longitude }) => known.places.set(number, { latitude, longitude }));
        blocks.forEach(block => known.blocks.add(block));
        return [...known.blocks];
    }
}

/** What the worker answers: { type: 'start' | 'unpack' | 'answer', version, ... }, each with its NameTables. */
export function nameService() {
    const tables = new Map();
    return request => {
        if (!tables.has(request.version)) tables.set(request.version, new NameTables());
        const own = tables.get(request.version);
        switch (request.type) {
            case 'start': return own.start(request.region, request.hubsFile, request.bytes);
            case 'unpack': return own.unpack(request.region, request.block, request.bytes);
            case 'answer': return own.readAnswer(request.event, request.told, request.timed);
            default: throw new Error(`Unknown request ${request.type}`);
        }
    };
}

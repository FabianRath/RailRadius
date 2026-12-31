// The files of station names by area (#481) as the page loads them: which of a region's blocks a view, a station's name
// or a numbered answer needs, and the names by station key once they are unpacked. DOM-free: the worker, the requests
// and the map are given to it (station-labels.js).
import {
    blockOfCell, blockOfNumber, CELL_ZOOMS, cellFile, cellsInView, FIRST_CELL_BLOCK, hubsOf
} from './label-grid.js';

// From which zoom the map draws the names of the block after the hubs (STATION_LABEL_TIERS in map.js)
const NEXT_ZOOM = 6;

/** What stands for the ID of a station the server names by number; no feed's IDs begin like it. */
export function numberKey(version, region, number) {
    return `#${version}/${region}/${number}`;
}

/**
 * The stream's parameters by which the server answers with numbers of the files of this version ('' for none yet),
 * and what was told with them, which NameTables.readAnswer needs; blocks: those of the region whose places are known.
 */
export function numberedRequest(version, region, blocks) {
    const params = blocks.length > 0 ? { numbers: version, known: `${region}:${bitsOf(blocks)}` }
        : { numbers: version };
    return { params, told: { version, region, blocks } };
}

/** A bit per number, eight to a byte, in base64url. */
function bitsOf(numbers) {
    const bytes = new Uint8Array((Math.max(...numbers) >> 3) + 1);
    numbers.forEach(number => { bytes[number >> 3] |= 1 << (number & 7); });
    return btoa(String.fromCharCode(...bytes)).replaceAll('+', '-').replaceAll('/', '_').replaceAll('=', '');
}

export class NameFiles {
    /** The version whose files the map and the next search use; null until the server has named one. */
    version = null;
    // `${version}/${region}` -> what is loaded of its files
    #regions = new Map();

    /**
     * json(path) and bytes(path) load a file of /tiles/names, unpack(request) has nameService answer, named(key, name)
     * takes a station's name in the interface language (language() names it) where it differs, changed() is told of new stations.
     */
    constructor({ json, bytes, unpack, language, named, changed }) {
        Object.assign(this, { json, bytes, unpack, language, named, changed });
    }

    use(version) {
        if (version === this.version) return;
        this.version = version;
        this.changed();
    }

    /** The parameters of a search from a place of the region; region: undefined if it is not known. */
    request(region) {
        const own = this.#regions.get(`${this.version}/${region}`);
        return numberedRequest(this.version ?? '', region, own?.known ?? []);
    }

    /**
     * The stations of a stream's packed event, without their names (name): { stopId, number, region, version,
     * latitude, longitude, transfers, … }. search: { told, timed } as the search was asked, which keeps what its first
     * event says of the numbers; the events in their order.
     */
    async read(search, { table, packed, transfers }) {
        if (table) {
            Object.assign(search, { version: table.version, region: table.region });
            this.use(table.version);
        }
        const { version, region, told, timed } = search;
        const { stations, known } = await this.unpack(
            { type: 'answer', version, event: { table, packed, transfers }, told, timed });
        this.#entry(version, region).known = known;
        return stations.map(station => ({ stopId: numberKey(version, region, station.number), ...station, region,
            version }));
    }

    /** Gives the stations of numbered answers their names and countries, loading the files that have them. */
    async name(stations) {
        const nameless = stations.filter(({ number, stopName }) => number !== undefined && stopName === undefined);
        const regions = Map.groupBy(nameless, ({ version, region }) => this.#entry(version, region));
        await Promise.all([...regions].map(async ([own, ofRegion]) => {
            await this.#hubs(own);
            if (ofRegion.some(({ number }) => !own.stations.has(number))) {
                const { firstNumbers } = await this.#next(own);
                const blocks = new Set(ofRegion.map(({ number }) => blockOfNumber(firstNumbers, number))
                    .filter(block => block >= FIRST_CELL_BLOCK));
                await Promise.all([...blocks].map(block => this.#block(own, block)));
            }
            ofRegion.forEach(station => {
                const { name, country } = own.stations.get(station.number);
                Object.assign(station, { stopName: name, country });
            });
        }));
    }

    /** Loads what the map names of the region in the view ([[west, south], [east, north]]) at the zoom. */
    async show(region, bounds, zoom) {
        const own = this.#entry(this.version, region);
        await this.#hubs(own);
        if (zoom < NEXT_ZOOM) return;
        const { grid, firstNumbers } = await this.#next(own);
        const blocks = cellsInView(grid, bounds).flatMap(cell => CELL_ZOOMS
            .map((from, half) => ({ block: blockOfCell(cell, half), from }))
            .filter(({ block, from }) => zoom >= from && firstNumbers[block + 1] > firstNumbers[block]));
        await Promise.all(blocks.map(({ block }) => this.#block(own, block)));
    }

    /**
     * The stations of this version's loaded blocks, { id, name, latitude, longitude, importance }; by region and
     * number, not by when they came, as of two equally important names in each other's way the first shows.
     */
    labels() {
        return [...this.#regions.values()].filter(own => own.version === this.version)
            .sort((a, b) => (a.region < b.region ? -1 : 1))
            .flatMap(own => [...own.stations.values()].sort((a, b) => a.number - b.number));
    }

    #entry(version, region) {
        const key = `${version}/${region}`;
        if (!this.#regions.has(key)) {
            this.#regions.set(key, { version, region, known: [], stations: new Map(), blocks: new Map() });
        }
        return this.#regions.get(key);
    }

    #path({ version, region }, name) {
        return `/tiles/names/${version}/${region}/${name}`;
    }

    #hubs(own) {
        own.hubs ??= this.json(this.#path(own, `hubs-${this.language()}.json`)).then(file => {
            const hubs = hubsOf(file);
            this.#name(own, file.shown);
            this.#keep(own, hubs);
            return { file };
        }).catch(error => this.#forget(own, 'hubs', error));
        return own.hubs;
    }

    #next(own) {
        own.next ??= this.#hubs(own).then(async ({ file }) => {
            const [bytes, shown] = await Promise.all([this.bytes(this.#path(own, 'next.bin')),
                this.json(this.#path(own, `names-${this.language()}.json`))]);
            const started = await this.unpack(
                { type: 'start', version: own.version, region: own.region, hubsFile: file, bytes });
            own.known = started.known;
            this.#name(own, shown);
            this.#keep(own, started.stations);
            return started;
        }).catch(error => this.#forget(own, 'next', error));
        return own.next;
    }

    #block(own, block) {
        if (!own.blocks.has(block)) {
            own.blocks.set(block, this.bytes(this.#path(own, cellFile(block))).then(async bytes => {
                const { stations, known } = await this.unpack(
                    { type: 'unpack', version: own.version, region: own.region, block, bytes });
                own.known = known;
                this.#keep(own, stations);
            }).catch(error => {
                own.blocks.delete(block);
                throw error;
            }));
        }
        return own.blocks.get(block);
    }

    /** So that whatever needs the file next asks for it again. */
    #forget(own, file, error) {
        own[file] = null;
        throw error;
    }

    #name(own, shown) {
        Object.entries(shown).forEach(([number, name]) => {
            this.named(numberKey(own.version, own.region, Number(number)), name);
        });
    }

    #keep(own, stations) {
        stations.forEach(({ number, name, country, importance, latitude, longitude }) => own.stations.set(number,
            { id: numberKey(own.version, own.region, number), number, name, country, importance, latitude, longitude }));
        this.changed();
    }
}

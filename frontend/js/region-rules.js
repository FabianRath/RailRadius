// Which region's timetable the browser engine loads (#258), without the page: /api/browser-data lists one file per
// region with the bounds of its stations, and the page keeps one stored data version per region. Also how far apart
// two places are.

export const EARTH_KM = 40075;
const KM_PER_DEGREE = EARTH_KM / 360;
// A region's longitudes as they lie on the world copies left of, on and right of the map's own
const WORLD_COPIES_DEG = [-360, 0, 360];
// Before regions, the one data version the browser had loaded; now the prefix of each region's key
const VERSION_KEY_PREFIX = 'railradius.browserDataVersion';

/** The localStorage key of the data version of the region this browser loaded last. */
export function versionKey(region) {
    return `${VERSION_KEY_PREFIX}.${region}`;
}

/**
 * Of the localStorage keys, those to remove: the key from before regions, and each region's that the server doesn't
 * list any more (a region merged or renamed).
 */
export function staleVersionKeys(keys, regions) {
    const listed = new Set(regions.map(({ region }) => versionKey(region)));
    return keys.filter(key => key === VERSION_KEY_PREFIX
        || (key.startsWith(`${VERSION_KEY_PREFIX}.`) && !listed.has(key)));
}

/**
 * The regions of a /api/browser-data answer; a server from before regions names only its one file at the top level,
 * which describes Europe.
 */
export function regionsOf(server) {
    return server.regions ?? [{ region: 'europe', version: server.version, path: server.path,
        sizeBytes: server.sizeBytes, bounds: null }];
}

/**
 * The region whose bounds ([west, south, east, north]) hold the point, the smallest if several do; null if none
 * does or the point has no coordinates.
 */
export function regionAt(regions, latitude, longitude) {
    if (latitude == null || longitude == null) return null;
    const holding = regions.filter(({ bounds }) => bounds != null && bounds[0] <= longitude
        && longitude <= bounds[2] && bounds[1] <= latitude && latitude <= bounds[3]);
    if (holding.length === 0) return null;
    return holding.reduce((smallest, region) => area(region.bounds) < area(smallest.bounds) ? region : smallest);
}

/** The centre of a view's bounds ([[west, south], [east, north]]) as { latitude, longitude }; null without bounds. */
export function centreOf(bounds) {
    if (!bounds) return null;
    const [[west, south], [east, north]] = bounds;
    return { latitude: (south + north) / 2, longitude: (west + east) / 2 };
}

/**
 * The region to load for a place ({ latitude, longitude }, a station or a view's centre): the one it lies in, else
 * the one the server's top-level fields describe (Europe), else the first.
 */
export function regionToLoad(server, place) {
    const regions = regionsOf(server);
    return regionAt(regions, place?.latitude, place?.longitude)
        ?? regions.find(({ version }) => version === server.version) ?? regions[0];
}

/**
 * The regions whose bounds overlap the view's ([[west, south], [east, north]]). The view's longitudes go past ±180
 * where the map shows the world again beside itself.
 */
export function regionsInView(regions, [[west, south], [east, north]]) {
    return regions.filter(({ bounds }) => bounds != null && bounds[1] <= north && south <= bounds[3]
        && WORLD_COPIES_DEG.some(shift => bounds[0] + shift <= east && west <= bounds[2] + shift));
}

/** The distance between two places ({ latitude, longitude }). */
export function distanceKm(a, b) {
    const east = (a.longitude - b.longitude) * Math.cos((a.latitude + b.latitude) * Math.PI / 360);
    return Math.hypot(east, a.latitude - b.latitude) * KM_PER_DEGREE;
}

function area([west, south, east, north]) {
    return (east - west) * (north - south);
}

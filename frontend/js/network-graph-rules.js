const MIN_SPAN_DEGREES = 0.01;

export function boundsOfStations(stations) {
    const bounds = {
        minLatitude: Infinity,
        maxLatitude: -Infinity,
        minLongitude: Infinity,
        maxLongitude: -Infinity,
    };
    for (const station of stations) {
        if (!Number.isFinite(station.latitude) || !Number.isFinite(station.longitude)) continue;
        bounds.minLatitude = Math.min(bounds.minLatitude, station.latitude);
        bounds.maxLatitude = Math.max(bounds.maxLatitude, station.latitude);
        bounds.minLongitude = Math.min(bounds.minLongitude, station.longitude);
        bounds.maxLongitude = Math.max(bounds.maxLongitude, station.longitude);
    }
    return bounds.minLatitude === Infinity ? null : bounds;
}

export function fitTransform(bounds, width, height, padding = 24) {
    const centerLatitude = (bounds.minLatitude + bounds.maxLatitude) / 2;
    const centerLongitude = (bounds.minLongitude + bounds.maxLongitude) / 2;
    const longitudeFactor = Math.cos(centerLatitude * Math.PI / 180);
    const longitudeSpan = Math.max((bounds.maxLongitude - bounds.minLongitude) * longitudeFactor,
        MIN_SPAN_DEGREES);
    const latitudeSpan = Math.max(bounds.maxLatitude - bounds.minLatitude, MIN_SPAN_DEGREES);
    const scale = Math.min(Math.max(1, width - padding * 2) / longitudeSpan,
        Math.max(1, height - padding * 2) / latitudeSpan);
    return {
        scale,
        longitudeFactor,
        offsetX: width / 2 - centerLongitude * longitudeFactor * scale,
        offsetY: height / 2 + centerLatitude * scale,
    };
}

export function screenPoint(station, transform) {
    return {
        x: station.longitude * transform.longitudeFactor * transform.scale + transform.offsetX,
        y: -station.latitude * transform.scale + transform.offsetY,
    };
}

// The visitor's station comes along from page to page (#467): the one last searched, typed or picked on any of them,
// never a page's own example. DOM-free.

export function createCarry() {
    let station = null;
    // Page name -> the station it was last given or chose itself
    const openedAt = new Map();
    return {
        /** The visitor chose the station (its ID) on the page. */
        chose(page, stationId) {
            station = stationId;
            openedAt.set(page, stationId);
        },
        /** The station to open the page at as it comes to be shown, null to leave it as it was. */
        arriving(page) {
            if (station === null || openedAt.get(page) === station) return null;
            openedAt.set(page, station);
            return station;
        },
    };
}

export const carry = createCarry();

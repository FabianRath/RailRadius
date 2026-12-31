// The visitor's station comes along from page to page (#467): the one last searched, typed or picked on any of them,
// never a page's own example. Only the search starts from a whole city (#423): on the other pages its
// main station stands for it. DOM-free.

export function createCarry() {
    // The station's or city's ID, and that of the station it is on the other pages: { id, stationId }
    let chosen = null;
    // Page name -> the ID it was last given or chose itself
    const openedAt = new Map();
    return {
        /** The visitor chose the station (its ID) on the page, or a city, which `stationId` stands for elsewhere. */
        chose(page, id, stationId = id) {
            chosen = { id, stationId };
            openedAt.set(page, id);
        },
        /** The station to open the page at as it comes to be shown, null to leave it as it was. */
        arriving(page) {
            if (chosen === null || openedAt.get(page) === chosen.id) return null;
            openedAt.set(page, chosen.id);
            return chosen.stationId;
        },
    };
}

export const carry = createCarry();

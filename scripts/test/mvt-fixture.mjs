// Vector tiles made by hand for the script tests: one layer of polygons, each with a class, in cells of a 64 x 64 grid.
export const CELLS = 64;
const EXTENT = 4096;

function varint(number) {
    const bytes = [];
    for (; number > 127; number = Math.floor(number / 128)) bytes.push(number % 128 + 128);
    return [...bytes, number];
}
const message = (field, content) => [...varint(field * 8 + 2), ...varint(content.length), ...content];
const text = (field, string) => message(field, [...new TextEncoder().encode(string)]);
const zigzag = number => number < 0 ? -2 * number - 1 : 2 * number;

/** A closed ring through the points as vector tile commands; pen: where the last one ended. */
function ringCommands(points, pen) {
    const steps = points.map(([x, y]) => {
        const to = [x * EXTENT / CELLS, y * EXTENT / CELLS];
        const step = [zigzag(to[0] - pen[0]), zigzag(to[1] - pen[1])];
        [pen[0], pen[1]] = to;
        return step;
    });
    return [9, ...steps[0], (points.length - 1) * 8 + 2, ...steps.slice(1).flat(), 15];
}

/** areas: { kind, rings } with the class and rings of points in cells. */
export function vectorTile(areas, layer = 'water') {
    const features = areas.map(({ rings }, index) => {
        const pen = [0, 0];
        const geometry = rings.flatMap(ring => ringCommands(ring, pen)).flatMap(varint);
        return message(2, [...varint(8), 1, ...message(2, [0, index]), ...varint(24), 3, ...message(4, geometry)]);
    });
    const content = [...text(1, layer), ...features.flat(), ...text(3, 'class'),
        ...areas.flatMap(({ kind }) => message(4, text(1, kind))), ...varint(40), ...varint(EXTENT)];
    return new Uint8Array(message(3, content));
}

export const square = (left, top, size) =>
    [[left, top], [left + size, top], [left + size, top + size], [left, top + size]];

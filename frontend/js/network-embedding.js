// Start positions of the admin network graph's layout (#325). A force layout started from random places tangles a
// network of tens of thousands of stations beyond repair, so each connected part is first laid out by its hop
// distances to a few pivot stations, projected onto their two main axes (Brandes and Pich's pivot MDS). That
// draws the network's shape from its links alone; the forces then only tidy it. DOM-free, for the worker and tests.

const PIVOTS = 40;
const POWER_ITERATIONS = 100;
// Packed parts lie in rows about this much wider than high, like the canvas.
const PACKING_ASPECT = 1.6;
// Space between packed parts, in links: wide enough that parts never read as linked.
const PART_GAP_LINKS = 6;

export function degreesOf(nodeCount, edges) {
    const degrees = new Uint32Array(nodeCount);
    for (const node of edges) degrees[node]++;
    return degrees;
}

/** Each node's neighbours: `neighbours[offsets[node]]` up to `neighbours[offsets[node + 1]]`. */
export function adjacencyOf(degrees, edges) {
    const offsets = new Uint32Array(degrees.length + 1);
    for (let node = 0; node < degrees.length; node++) offsets[node + 1] = offsets[node] + degrees[node];
    const filled = offsets.slice(0, degrees.length);
    const neighbours = new Uint32Array(edges.length);
    for (let link = 0; link < edges.length; link += 2) {
        neighbours[filled[edges[link]]++] = edges[link + 1];
        neighbours[filled[edges[link + 1]]++] = edges[link];
    }
    return { offsets, neighbours };
}

/** Lays out each connected part with links about `linkDistance` long and packs the parts side by side (`packParts`).
 * Returns { x, y, parts }: parts as lists of nodes, largest first. */
export function startPositions(adjacency, nodeCount, linkDistance) {
    const x = new Float64Array(nodeCount);
    const y = new Float64Array(nodeCount);
    const parts = partsOf(adjacency, nodeCount);
    const indexOf = new Int32Array(nodeCount);
    parts.forEach(nodes => embedPart(adjacency, nodes, indexOf, x, y, linkDistance));
    packParts(parts, x, y, linkDistance);
    return { x, y, parts };
}

/** The connected parts as lists of nodes, largest first; the BFS order puts linked nodes near each other. */
function partsOf({ offsets, neighbours }, nodeCount) {
    const seen = new Uint8Array(nodeCount);
    const parts = [];
    for (let start = 0; start < nodeCount; start++) {
        if (seen[start]) continue;
        seen[start] = 1;
        const nodes = [start];
        for (let index = 0; index < nodes.length; index++) {
            for (let edge = offsets[nodes[index]]; edge < offsets[nodes[index] + 1]; edge++) {
                if (seen[neighbours[edge]]) continue;
                seen[neighbours[edge]] = 1;
                nodes.push(neighbours[edge]);
            }
        }
        parts.push(nodes);
    }
    return parts.sort((a, b) => b.length - a.length);
}

function embedPart(adjacency, nodes, indexOf, x, y, linkDistance) {
    if (nodes.length < 3) {
        nodes.forEach((node, index) => {
            x[node] = index * linkDistance;
            y[node] = 0;
        });
    } else {
        const distances = pivotDistances(adjacency, nodes, indexOf);
        const pivotCount = distances.length / nodes.length;
        const axes = mainAxes(distances, nodes.length, pivotCount);
        nodes.forEach((node, index) => {
            x[node] = project(distances, nodes.length, pivotCount, index, axes[0]);
            y[node] = project(distances, nodes.length, pivotCount, index, axes[1]);
        });
        scaleToLinkDistance(adjacency, nodes, x, y, linkDistance);
    }
}

/** Hop distances from up to PIVOTS pivots, each the node farthest from those before, centred per pivot:
 * `distances[pivot * nodes.length + index]` for the node `nodes[index]`. Writes those indices into `indexOf`; a part's
 * links stay inside it, so what other parts left there is never read. */
function pivotDistances({ offsets, neighbours }, nodes, indexOf) {
    const size = nodes.length;
    const pivotCount = Math.min(PIVOTS, size);
    nodes.forEach((node, index) => { indexOf[node] = index; });
    const distances = new Float64Array(pivotCount * size);
    const nearestPivot = new Float64Array(size).fill(Infinity);
    const queue = new Int32Array(size);
    let pivot = 0;
    for (let p = 0; p < pivotCount; p++) {
        const column = distances.subarray(p * size, (p + 1) * size);
        column.fill(-1);
        column[pivot] = 0;
        queue[0] = pivot;
        for (let head = 0, tail = 1; head < tail; head++) {
            const index = queue[head];
            const node = nodes[index];
            for (let edge = offsets[node]; edge < offsets[node + 1]; edge++) {
                const next = indexOf[neighbours[edge]];
                if (column[next] >= 0) continue;
                column[next] = column[index] + 1;
                queue[tail++] = next;
            }
        }
        let mean = 0;
        for (let index = 0; index < size; index++) {
            nearestPivot[index] = Math.min(nearestPivot[index], column[index]);
            if (nearestPivot[index] > nearestPivot[pivot]) pivot = index;
            mean += column[index] / size;
        }
        for (let index = 0; index < size; index++) column[index] -= mean;
    }
    return distances;
}

/** The two leading eigenvectors of the pivots' covariance, by power iteration. */
function mainAxes(distances, size, pivotCount) {
    const covariance = new Float64Array(pivotCount * pivotCount);
    for (let a = 0; a < pivotCount; a++) {
        for (let b = a; b < pivotCount; b++) {
            let sum = 0;
            for (let index = 0; index < size; index++) sum += distances[a * size + index] * distances[b * size + index];
            covariance[a * pivotCount + b] = sum;
            covariance[b * pivotCount + a] = sum;
        }
    }
    const first = leadingVector(covariance, pivotCount, null);
    return [first, leadingVector(covariance, pivotCount, first)];
}

function leadingVector(matrix, dimension, orthogonalTo) {
    let vector = Float64Array.from({ length: dimension }, (_, index) => 1 + index % 3);
    for (let iteration = 0; iteration < POWER_ITERATIONS; iteration++) {
        const next = new Float64Array(dimension);
        for (let row = 0; row < dimension; row++) {
            for (let column = 0; column < dimension; column++) {
                next[row] += matrix[row * dimension + column] * vector[column];
            }
        }
        if (orthogonalTo) {
            const overlap = next.reduce((sum, value, index) => sum + value * orthogonalTo[index], 0);
            for (let index = 0; index < dimension; index++) next[index] -= overlap * orthogonalTo[index];
        }
        const length = Math.hypot(...next);
        if (length === 0) return vector.fill(0);
        vector = next.map(value => value / length);
    }
    return vector;
}

function project(distances, size, pivotCount, index, axis) {
    let sum = 0;
    for (let pivot = 0; pivot < pivotCount; pivot++) sum += distances[pivot * size + index] * axis[pivot];
    return sum;
}

/** Scales by the median link: long lines would make the mean too long and squash the dense parts. */
function scaleToLinkDistance({ offsets, neighbours }, nodes, x, y, linkDistance) {
    const lengths = [];
    for (const node of nodes) {
        for (let edge = offsets[node]; edge < offsets[node + 1]; edge++) {
            lengths.push(Math.hypot(x[neighbours[edge]] - x[node], y[neighbours[edge]] - y[node]));
        }
    }
    const median = lengths.sort((a, b) => a - b)[lengths.length >> 1];
    const scale = median > 0 ? linkDistance / median : 1;
    for (const node of nodes) {
        x[node] *= scale;
        y[node] *= scale;
    }
}

export function boxOf(nodes, x, y) {
    const box = { minX: Infinity, minY: Infinity, maxX: -Infinity, maxY: -Infinity };
    for (const node of nodes) {
        box.minX = Math.min(box.minX, x[node]);
        box.minY = Math.min(box.minY, y[node]);
        box.maxX = Math.max(box.maxX, x[node]);
        box.maxY = Math.max(box.maxY, y[node]);
    }
    return box;
}

/**
 * Moves the parts where they are now into rows, left to right and largest first, PART_GAP_LINKS links apart and the
 * whole centred on the origin. Run after every layout step too, so the forces can't push one part into another.
 */
export function packParts(parts, x, y, linkDistance) {
    const gap = PART_GAP_LINKS * linkDistance;
    const boxes = parts.map(nodes => boxOf(nodes, x, y));
    const area = boxes.reduce((sum, box) => sum + (box.maxX - box.minX + gap) * (box.maxY - box.minY + gap), 0);
    const rowWidth = Math.max(...boxes.map(box => box.maxX - box.minX), Math.sqrt(area * PACKING_ASPECT));
    let left = 0;
    let top = 0;
    let rowHeight = 0;
    const shifts = boxes.map(box => {
        const width = box.maxX - box.minX;
        if (left > 0 && left + width > rowWidth) {
            left = 0;
            top += rowHeight + gap;
            rowHeight = 0;
        }
        const shift = { dx: left - box.minX, dy: top - box.minY };
        left += width + gap;
        rowHeight = Math.max(rowHeight, box.maxY - box.minY);
        return shift;
    });
    const centreX = rowWidth / 2;
    const centreY = (top + rowHeight) / 2;
    parts.forEach((nodes, part) => {
        for (const node of nodes) {
            x[node] += shifts[part].dx - centreX;
            y[node] += shifts[part].dy - centreY;
        }
    });
}

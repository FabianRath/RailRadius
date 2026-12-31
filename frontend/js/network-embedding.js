// Start positions of the graph page's layout (#466). A force layout started from random places tangles a network of
// thousands of stations beyond repair, so the graph is first laid out by its hop
// distances to a few pivot stations, projected onto their two main axes (Brandes and Pich's pivot MDS). That
// draws the network's shape from its links alone; the forces then only tidy it. DOM-free, for the worker and tests.

const PIVOTS = 40;
const POWER_ITERATIONS = 100;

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

/** Lays out a graph in which every node is linked to every other, maybe over more, with links about `linkDistance`
 * long. Returns { x, y }. */
export function startPositions(adjacency, nodeCount, linkDistance) {
    const x = new Float64Array(nodeCount);
    const y = new Float64Array(nodeCount);
    if (nodeCount < 3) {
        for (let node = 0; node < nodeCount; node++) x[node] = node * linkDistance;
    } else {
        const distances = pivotDistances(adjacency, nodeCount);
        const pivotCount = distances.length / nodeCount;
        const axes = mainAxes(distances, nodeCount, pivotCount);
        for (let node = 0; node < nodeCount; node++) {
            x[node] = project(distances, nodeCount, node, axes[0]);
            y[node] = project(distances, nodeCount, node, axes[1]);
        }
        scaleToLinkDistance(adjacency, x, y, linkDistance);
    }
    return { x, y };
}

/** Hop distances from up to PIVOTS pivots, each the node farthest from those before, centred per pivot:
 * `distances[pivot * size + node]`. */
function pivotDistances({ offsets, neighbours }, size) {
    const pivotCount = Math.min(PIVOTS, size);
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
            const node = queue[head];
            for (let edge = offsets[node]; edge < offsets[node + 1]; edge++) {
                const next = neighbours[edge];
                if (column[next] >= 0) continue;
                column[next] = column[node] + 1;
                queue[tail++] = next;
            }
        }
        let mean = 0;
        for (let node = 0; node < size; node++) {
            nearestPivot[node] = Math.min(nearestPivot[node], column[node]);
            if (nearestPivot[node] > nearestPivot[pivot]) pivot = node;
            mean += column[node] / size;
        }
        for (let node = 0; node < size; node++) column[node] -= mean;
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

function project(distances, size, index, axis) {
    let sum = 0;
    for (let pivot = 0; pivot < axis.length; pivot++) sum += distances[pivot * size + index] * axis[pivot];
    return sum;
}

/** Scales by the median link: long lines would make the mean too long and squash the dense parts. */
export function scaleToLinkDistance({ offsets, neighbours }, x, y, linkDistance) {
    const lengths = [];
    for (let node = 0; node < x.length; node++) {
        for (let edge = offsets[node]; edge < offsets[node + 1]; edge++) {
            lengths.push(Math.hypot(x[neighbours[edge]] - x[node], y[neighbours[edge]] - y[node]));
        }
    }
    const median = lengths.sort((a, b) => a - b)[lengths.length >> 1];
    const scale = median > 0 ? linkDistance / median : 1;
    for (let node = 0; node < x.length; node++) {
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

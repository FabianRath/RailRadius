// Where each station of the whole network lies in its picture, a metro map of the world's railways (#488, #490). The
// one place that decides the picture; scripts/graph-layout.mjs reads and writes around it. Each connected part starts
// from where its stations lie on the map, its links are drawn to about the same length (`network-forces.mjs`) and its
// lines turned to multiples of 45 degrees (`metro-lines.mjs`), then the parts are put next to each other
// (`place-parts.mjs`). The same input gives the same picture.
import { adjacencyOf, degreesOf, scaleToLinkDistance, startPositions } from '../../frontend/js/network-embedding.js';
import { straightenLines } from './metro-lines.mjs';
import { evenOutLinks } from './network-forces.mjs';
import { middleOf, placeParts } from './place-parts.mjs';
import { railLinks } from './rail-links.mjs';

// The length of a link in the picture, as in the graph page's own layout, whose size of dots fits it. The file's whole
// numbers turn half of the links by less than 0.4 degrees, which can't be told from none, zoomed in or not.
const LINK_LENGTH = 30;

/**
 * `edges` holds each link as two consecutive station indices, `coordinates` each station's place on the map
 * ({ latitude, longitude }), undefined where it has none. Returns { x, y }.
 */
export function layOutNetwork(edges, coordinates) {
    const x = new Float64Array(coordinates.length);
    const y = new Float64Array(coordinates.length);
    const parts = partsOf(coordinates.length, railLinks(edges, coordinates));
    for (const { nodes, links } of parts) {
        const part = layOutPart(links, nodes.map(node => coordinates[node]));
        nodes.forEach((node, index) => {
            x[node] = part.x[index];
            y[node] = part.y[index];
        });
    }
    placeParts(parts, coordinates, x, y);
    return { x: x.map(place => place * LINK_LENGTH), y: y.map(place => place * LINK_LENGTH) };
}

function layOutPart(links, coordinates) {
    const adjacency = adjacencyOf(degreesOf(coordinates.length, links), links);
    const { x, y } = placesOnMap(adjacency, coordinates);
    scaleToLinkDistance(adjacency, x, y, 1);
    evenOutLinks(links, x, y);
    scaleToLinkDistance(adjacency, x, y, 1);
    straightenLines(links, x, y);
    scaleToLinkDistance(adjacency, x, y, 1);
    return { x, y };
}

/** Where the part's stations lie on the map, one without coordinates in the middle of its neighbours; a part wholly
 * without starts from its links alone. */
function placesOnMap(adjacency, coordinates) {
    const middle = middleOf(coordinates);
    if (!middle) return startPositions(adjacency, coordinates.length, 1);
    const eastPerDegree = Math.cos(middle.latitude * Math.PI / 180);
    const x = Float64Array.from(coordinates, place => place ? place.longitude * eastPerDegree : NaN);
    const y = Float64Array.from(coordinates, place => place ? -place.latitude : NaN);
    let missing = [...x.keys()].filter(node => !coordinates[node]);
    while (missing.length > 0) {
        const placed = missing.map(node => [node, placedNeighbours(adjacency, node, x)])
            .filter(([, neighbours]) => neighbours.length > 0);
        const places = placed.map(([node, neighbours]) => [node, mean(neighbours, x), mean(neighbours, y)]);
        for (const [node, atX, atY] of places) {
            x[node] = atX;
            y[node] = atY;
        }
        missing = missing.filter(node => Number.isNaN(x[node]));
    }
    return { x, y };
}

function placedNeighbours({ offsets, neighbours }, node, x) {
    return [...neighbours.subarray(offsets[node], offsets[node + 1])].filter(other => !Number.isNaN(x[other]));
}

function mean(nodes, values) {
    return nodes.reduce((sum, node) => sum + values[node], 0) / nodes.length;
}

/**
 * The connected parts, largest first, each as its `nodes` and its `links`, which number the nodes by their place in
 * `nodes`. The breadth-first order puts linked nodes near each other.
 */
function partsOf(nodeCount, edges) {
    const { offsets, neighbours } = adjacencyOf(degreesOf(nodeCount, edges), edges);
    const partOf = new Int32Array(nodeCount).fill(-1);
    const indexOf = new Int32Array(nodeCount);
    const parts = [];
    for (let start = 0; start < nodeCount; start++) {
        if (partOf[start] >= 0) continue;
        partOf[start] = parts.length;
        const nodes = [start];
        for (let index = 0; index < nodes.length; index++) {
            indexOf[nodes[index]] = index;
            for (let edge = offsets[nodes[index]]; edge < offsets[nodes[index] + 1]; edge++) {
                if (partOf[neighbours[edge]] >= 0) continue;
                partOf[neighbours[edge]] = parts.length;
                nodes.push(neighbours[edge]);
            }
        }
        parts.push({ nodes, links: [] });
    }
    for (let link = 0; link < edges.length; link += 2) {
        parts[partOf[edges[link]]].links.push(indexOf[edges[link]], indexOf[edges[link + 1]]);
    }
    return parts.sort((a, b) => b.nodes.length - a.nodes.length);
}

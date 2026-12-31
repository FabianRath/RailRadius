/**
 * For each node the ends of its links, as indexes into `edges` (each link as two consecutive node indices): the node at
 * the other end is `edges[end ^ 1]`, the link's index `end >> 1`.
 */
export function linkEnds(nodeCount, edges) {
    const ends = Array.from({ length: nodeCount }, () => []);
    edges.forEach((node, end) => ends[node].push(end));
    return ends;
}

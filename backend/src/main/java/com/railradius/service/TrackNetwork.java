package com.railradius.service;

import com.railradius.util.Coordinates;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntConsumer;
import java.util.stream.IntStream;

/**
 * The OSM running track as a graph (#110, #112): its vertices are the junctions (OSM nodes where the track splits or
 * ends), its edges the chains of track between two junctions, each with the nodes it passes as its geometry. Points
 * are all those nodes, junctions first (point j is junction j), then each chain's inner points in order. A chain's
 * positions run from 0 (its first junction) over its inner points to its last junction. A grid over all points finds
 * the track near a station. A chain is rail or light rail all along (#114): where the kind changes, the node is a
 * junction. Written by {@link TrackNetworkExtract} as a {@link BinaryBlocks} file, read by {@link TrackLines}. Only
 * the junctions and chains are searched and held as a graph: a tenth of the nodes in Europe.
 */
final class TrackNetwork {

    static final int FORMAT_VERSION = 3;
    static final double E7 = 1e7;

    private static final double CELL_DEG = 0.01;
    private static final double METERS_PER_DEGREE = 111_320;
    // Offsets that make every cell row and column of the globe non-negative, so a cell key fits an int
    private static final int CELL_ROW_OFFSET = (int) Math.ceil(90 / CELL_DEG);
    private static final int CELL_COLUMNS = (int) Math.ceil(360 / CELL_DEG) + 1;
    private static final int CELL_COLUMN_OFFSET = (int) Math.ceil(180 / CELL_DEG);

    private final int[] latE7;
    private final int[] lonE7;
    private final int[] chainFrom;
    private final int[] chainTo;
    // Chain c's inner points are chainPointStart[c] .. chainPointStart[c + 1]); chainPointStart[0] is the junction count
    private final int[] chainPointStart;
    private final double[] chainMeters;
    // The light rail chains in ascending order, and per chain whether it is one
    private final int[] lightRailChains;
    private final boolean[] lightRail;
    // Junction j's chains are junctionChains[junctionChainStart[j] .. junctionChainStart[j + 1]), loops left out
    private final int[] junctionChainStart;
    private final int[] junctionChains;
    // Grid: the points of cell cellKeys[i] are cellPoints[cellStart[i] .. cellStart[i + 1])
    private final int[] cellKeys;
    private final int[] cellStart;
    private final int[] cellPoints;

    private TrackNetwork(int[] latE7, int[] lonE7, int[] chainFrom, int[] chainTo, int[] chainPointStart,
                         int[] lightRailChains) {
        this.latE7 = latE7;
        this.lonE7 = lonE7;
        this.chainFrom = chainFrom;
        this.chainTo = chainTo;
        this.chainPointStart = chainPointStart;
        this.lightRailChains = lightRailChains;
        lightRail = new boolean[chainFrom.length];
        for (int c : lightRailChains) lightRail[c] = true;
        chainMeters = new double[chainFrom.length];
        for (int c = 0; c < chainFrom.length; c++) {
            for (int pos = 1; pos <= lastPosition(c); pos++) {
                chainMeters[c] += distanceMeters(pointAt(c, pos - 1), pointAt(c, pos));
            }
        }
        junctionChainStart = new int[junctionCount() + 1];
        for (int c = 0; c < chainFrom.length; c++) {
            if (chainFrom[c] == chainTo[c]) continue;
            junctionChainStart[chainFrom[c] + 1]++;
            junctionChainStart[chainTo[c] + 1]++;
        }
        for (int j = 0; j < junctionCount(); j++) junctionChainStart[j + 1] += junctionChainStart[j];
        junctionChains = new int[junctionChainStart[junctionCount()]];
        int[] filled = Arrays.copyOf(junctionChainStart, junctionCount());
        for (int c = 0; c < chainFrom.length; c++) {
            if (chainFrom[c] == chainTo[c]) continue;
            junctionChains[filled[chainFrom[c]]++] = c;
            junctionChains[filled[chainTo[c]]++] = c;
        }
        long[] keyed = new long[latE7.length];
        for (int p = 0; p < keyed.length; p++) keyed[p] = (long) cellKey(lat(p), lon(p)) << Integer.SIZE | p;
        Arrays.sort(keyed);
        cellPoints = new int[keyed.length];
        int[] keys = new int[keyed.length];
        int[] starts = new int[keyed.length + 1];
        int cells = 0;
        for (int i = 0; i < keyed.length; i++) {
            int key = (int) (keyed[i] >>> Integer.SIZE);
            if (cells == 0 || keys[cells - 1] != key) {
                keys[cells] = key;
                starts[cells++] = i;
            }
            cellPoints[i] = (int) keyed[i];
        }
        starts[cells] = keyed.length;
        cellKeys = Arrays.copyOf(keys, cells);
        cellStart = Arrays.copyOf(starts, cells + 1);
    }

    private record Chain(int from, int to, int[] innerNodes, boolean lightRail) {
    }

    /** Each node's neighbours: node n's are neighbours[start[n] .. start[n + 1]), over light rail where marked. */
    private record Neighbours(int[] start, int[] neighbours, boolean[] lightRail) {
    }

    /**
     * The graph of the nodes' positions and the track pieces between them, each one (a << 32 | b) with a < b: the
     * rail pieces, then the light rail ones. Nodes with other than two neighbours become junctions, so do nodes
     * between a rail and a light rail piece, and one node of each ring of track without any.
     */
    static TrackNetwork of(int[] nodeLatE7, int[] nodeLonE7, long[] railEdges, long[] lightRailEdges) {
        int nodeCount = nodeLatE7.length;
        Neighbours graph = neighbours(nodeCount, railEdges, lightRailEdges);
        int[] neighbourStart = graph.start;
        boolean[] junction = new boolean[nodeCount];
        for (int n = 0; n < nodeCount; n++) {
            int first = neighbourStart[n];
            junction[n] = neighbourStart[n + 1] - first != 2 || graph.lightRail[first] != graph.lightRail[first + 1];
        }
        boolean[] walked = new boolean[nodeCount];
        List<Chain> chains = new ArrayList<>();
        for (int start = 0; start < nodeCount; start++) {
            if (!junction[start]) continue;
            for (int i = neighbourStart[start]; i < neighbourStart[start + 1]; i++) {
                Chain chain = walk(start, i, graph, junction);
                // A chain is walked from both its ends: keep it from the first
                boolean seen = chain.innerNodes.length == 0 ? start > chain.to : walked[chain.innerNodes[0]];
                if (seen) continue;
                for (int n : chain.innerNodes) walked[n] = true;
                chains.add(chain);
            }
        }
        // A ring of track has no junction, so no walk above reached it: one of its nodes becomes its junction
        for (int n = 0; n < nodeCount; n++) {
            if (walked[n] || junction[n]) continue;
            junction[n] = true;
            Chain ring = walk(n, neighbourStart[n], graph, junction);
            for (int inner : ring.innerNodes) walked[inner] = true;
            chains.add(ring);
        }
        return fromChains(nodeLatE7, nodeLonE7, junction, chains);
    }

    private static Neighbours neighbours(int nodeCount, long[] railEdges, long[] lightRailEdges) {
        int[] start = new int[nodeCount + 1];
        for (long[] edges : List.of(railEdges, lightRailEdges)) {
            for (long edge : edges) {
                start[(int) (edge >>> Integer.SIZE) + 1]++;
                start[(int) edge + 1]++;
            }
        }
        for (int n = 0; n < nodeCount; n++) start[n + 1] += start[n];
        int[] filled = Arrays.copyOf(start, nodeCount);
        int[] neighbours = new int[start[nodeCount]];
        boolean[] lightRail = new boolean[neighbours.length];
        for (long[] edges : List.of(railEdges, lightRailEdges)) {
            for (long edge : edges) {
                int a = (int) (edge >>> Integer.SIZE), b = (int) edge;
                lightRail[filled[a]] = edges == lightRailEdges;
                neighbours[filled[a]++] = b;
                lightRail[filled[b]] = edges == lightRailEdges;
                neighbours[filled[b]++] = a;
            }
        }
        return new Neighbours(start, neighbours, lightRail);
    }

    /** The chain from the junction over its neighbour in slot firstSlot up to the next junction. */
    private static Chain walk(int start, int firstSlot, Neighbours graph, boolean[] junction) {
        IntStream.Builder inner = IntStream.builder();
        int previous = start, node = graph.neighbours[firstSlot];
        while (!junction[node]) {
            inner.add(node);
            int next = graph.neighbours[graph.start[node]];
            if (next == previous) next = graph.neighbours[graph.start[node] + 1];
            previous = node;
            node = next;
        }
        return new Chain(start, node, inner.build().toArray(), graph.lightRail[firstSlot]);
    }

    /** Numbers the junctions first, in node order, then each chain's inner nodes. */
    private static TrackNetwork fromChains(int[] nodeLatE7, int[] nodeLonE7, boolean[] junction, List<Chain> chains) {
        int[] pointOf = new int[junction.length];
        int points = 0;
        for (int n = 0; n < junction.length; n++) {
            if (junction[n]) pointOf[n] = points++;
        }
        int[] chainFrom = new int[chains.size()];
        int[] chainTo = new int[chains.size()];
        int[] chainPointStart = new int[chains.size() + 1];
        IntStream.Builder lightRailChains = IntStream.builder();
        chainPointStart[0] = points;
        for (int c = 0; c < chains.size(); c++) {
            Chain chain = chains.get(c);
            chainFrom[c] = pointOf[chain.from];
            chainTo[c] = pointOf[chain.to];
            for (int n : chain.innerNodes) pointOf[n] = points++;
            chainPointStart[c + 1] = points;
            if (chain.lightRail) lightRailChains.add(c);
        }
        int[] latE7 = new int[points];
        int[] lonE7 = new int[points];
        for (int n = 0; n < junction.length; n++) {
            latE7[pointOf[n]] = nodeLatE7[n];
            lonE7[pointOf[n]] = nodeLonE7[n];
        }
        return new TrackNetwork(latE7, lonE7, chainFrom, chainTo, chainPointStart, lightRailChains.build().toArray());
    }

    static TrackNetwork read(Path file) throws IOException {
        try (BinaryBlocks.Reader reader = new BinaryBlocks.Reader(file, FORMAT_VERSION)) {
            TrackNetwork network = new TrackNetwork(reader.ints(), reader.ints(), reader.ints(), reader.ints(),
                    reader.ints(), reader.ints());
            reader.checkAllRead();
            return network;
        }
    }

    /** The hash names what the network was built from. */
    void write(Path file, byte[] hash) throws IOException {
        try (BinaryBlocks.Writer writer = new BinaryBlocks.Writer(file, FORMAT_VERSION, hash)) {
            writer.ints(latE7);
            writer.ints(lonE7);
            writer.ints(chainFrom);
            writer.ints(chainTo);
            writer.ints(chainPointStart);
            writer.ints(lightRailChains);
        }
    }

    int pointCount() {
        return latE7.length;
    }

    int junctionCount() {
        return chainPointStart[0];
    }

    int chainCount() {
        return chainFrom.length;
    }

    double lat(int point) {
        return latE7[point] / E7;
    }

    double lon(int point) {
        return lonE7[point] / E7;
    }

    boolean isJunction(int point) {
        return point < junctionCount();
    }

    /** The chain an inner point lies on: the last one whose inner points start at or before it. */
    int chainOf(int innerPoint) {
        int low = 0, high = chainCount() - 1;
        while (low < high) {
            int middle = (low + high + 1) >>> 1;
            if (chainPointStart[middle] <= innerPoint) {
                low = middle;
            } else {
                high = middle - 1;
            }
        }
        return low;
    }

    /** An inner point's position on its chain. */
    int positionOf(int innerPoint) {
        return innerPoint - chainPointStart[chainOf(innerPoint)] + 1;
    }

    /** The position of the chain's last junction. */
    int lastPosition(int chain) {
        return chainPointStart[chain + 1] - chainPointStart[chain] + 1;
    }

    int pointAt(int chain, int position) {
        if (position == 0) return chainFrom[chain];
        if (position == lastPosition(chain)) return chainTo[chain];
        return chainPointStart[chain] + position - 1;
    }

    int chainFrom(int chain) {
        return chainFrom[chain];
    }

    /** The junction at the chain's other end. */
    int otherEnd(int chain, int junction) {
        return chainFrom[chain] == junction ? chainTo[chain] : chainFrom[chain];
    }

    double chainMeters(int chain) {
        return chainMeters[chain];
    }

    boolean isLightRail(int chain) {
        return lightRail[chain];
    }

    /** The chains that lead from the junction to another one. */
    void forEachChain(int junction, IntConsumer action) {
        for (int i = junctionChainStart[junction]; i < junctionChainStart[junction + 1]; i++) {
            action.accept(junctionChains[i]);
        }
    }

    double distanceMeters(int a, int b) {
        return Coordinates.distanceMeters(lat(a), lon(a), lat(b), lon(b));
    }

    /** Every point within radiusMeters of the position. */
    void forEachPointNear(double lat, double lon, double radiusMeters, IntConsumer action) {
        double latRadiusDeg = radiusMeters / METERS_PER_DEGREE;
        double lonRadiusDeg = latRadiusDeg / Math.max(Math.cos(Math.toRadians(lat)), CELL_DEG);
        int firstRow = cellRow(lat - latRadiusDeg), lastRow = cellRow(lat + latRadiusDeg);
        int firstColumn = cellColumn(lon - lonRadiusDeg), lastColumn = cellColumn(lon + lonRadiusDeg);
        for (int row = firstRow; row <= lastRow; row++) {
            for (int column = firstColumn; column <= lastColumn; column++) {
                int cell = Arrays.binarySearch(cellKeys, row * CELL_COLUMNS + column);
                if (cell < 0) continue;
                for (int i = cellStart[cell]; i < cellStart[cell + 1]; i++) {
                    int p = cellPoints[i];
                    if (Coordinates.distanceMeters(lat, lon, lat(p), lon(p)) <= radiusMeters) action.accept(p);
                }
            }
        }
    }

    private static int cellKey(double lat, double lon) {
        return cellRow(lat) * CELL_COLUMNS + cellColumn(lon);
    }

    private static int cellRow(double lat) {
        return (int) Math.floor(lat / CELL_DEG) + CELL_ROW_OFFSET;
    }

    private static int cellColumn(double lon) {
        return (int) Math.floor(lon / CELL_DEG) + CELL_COLUMN_OFFSET;
    }
}

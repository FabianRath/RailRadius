package com.railradius.service;

import com.railradius.util.Coordinates;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntConsumer;
import java.util.function.LongConsumer;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

/**
 * The OSM running track as a graph (#110, #112): its vertices are the junctions (OSM nodes where the track splits or
 * ends), its edges the chains of track between two junctions, each with the nodes it passes as its geometry. Points
 * are all those nodes, junctions first (point j is junction j), then each chain's inner points in order. A chain's
 * positions run from 0 (its first junction) over its inner points to its last junction. Grids over all points
 * ({@link RunGrid}) and over the long pieces between two of them ({@link CellGrid}) find the track near a station. A
 * chain is of one
 * {@link Kind} all along (#114, #129): where the kind changes, the node is a junction. Written by
 * {@link TrackNetworkExtract} as a {@link BinaryBlocks} file, read by {@link TrackLines}.
 * Only the junctions and chains are searched and held as a graph: a tenth of the nodes in Europe.
 */
final class TrackNetwork {

    static final int FORMAT_VERSION = 4;
    static final double E7 = 1e7;

    // A piece of track this long can pass a station without a point near it, so pieces from here on have a grid too:
    // a shorter one is missed only by a station more than 346 m beside it. All pieces would double the grid
    private static final double LONG_PIECE_METERS = 400;
    // A long piece is in the cells of its places this far apart, and is looked up half as far beyond the radius
    private static final double PIECE_STEP_METERS = 200;

    /**
     * What a chain is, cheapest first, with how much more riding it costs than rail ({@link TrackRoutes}). OSM tags
     * many S-Bahn lines light rail (#114), but also Stadtbahn lines that run beside a main line and cut its corners
     * (Budapest - Gödöllő, Köln - Bonn) by up to 15 %: twice the cost keeps trains on the main line there, while an
     * S-Bahn whose own track is all light rail still finds it before the main line's detour. Construction is a main
     * or branch line being rebuilt or electrified while trains run (#129), but also a new line no train runs on yet:
     * at twice the cost a new line pulls trains off the old one only where it saves more than half the way. Tram-trains
     * run on street tram track in town, and some suburban lines on track OSM tags subway (#129): four times the cost
     * leaves the city's trams and metros to trains that have no other track.
     */
    enum Kind {
        RAIL(1), LIGHT_RAIL(2), CONSTRUCTION(2), TRAM(4), SUBWAY(4);

        private static final Kind[] ALL = values();

        final double costFactor;

        Kind(double costFactor) {
            this.costFactor = costFactor;
        }
    }

    private final int[] latE7;
    private final int[] lonE7;
    private final int[] chainFrom;
    private final int[] chainTo;
    // Chain c's inner points are chainPointStart[c] .. chainPointStart[c + 1]); chainPointStart[0] is the junction count
    private final int[] chainPointStart;
    private final double[] chainMeters;
    // Per chain the ordinal of its Kind
    private final byte[] chainKind;
    // Junction j's chains are junctionChains[junctionChainStart[j] .. junctionChainStart[j + 1]), loops left out
    private final int[] junctionChainStart;
    private final int[] junctionChains;
    private final RunGrid pointGrid;
    // The long pieces: one that starts at an inner point by that point, a chain's first by pointCount() + chain
    private final CellGrid longPieceGrid;

    /** The network as its file holds it, without what is looked up in it: building the network needs no more. */
    record Track(int[] latE7, int[] lonE7, int[] chainFrom, int[] chainTo, int[] chainPointStart,
                 byte[] chainKind) {

        /** The junctions are the first points, the chains' inner points follow. */
        int junctionCount() {
            return chainPointStart[0];
        }

        /** The hash names what the network was built from. */
        void write(Path file, byte[] hash) throws IOException {
            try (BinaryBlocks.Writer writer = new BinaryBlocks.Writer(file, FORMAT_VERSION, hash)) {
                writer.ints(latE7);
                writer.ints(lonE7);
                writer.ints(chainFrom);
                writer.ints(chainTo);
                writer.ints(chainPointStart);
                writer.bytes(chainKind);
            }
        }
    }

    TrackNetwork(Track track) {
        latE7 = track.latE7;
        lonE7 = track.lonE7;
        chainFrom = track.chainFrom;
        chainTo = track.chainTo;
        chainPointStart = track.chainPointStart;
        chainKind = track.chainKind;
        chainMeters = new double[chainFrom.length];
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
        pointGrid = new RunGrid(latE7.length, p -> CellGrid.entry(lat(p), lon(p), 0));
        // Each chain writes its own length only
        longPieceGrid = new CellGrid(LongStream.range(0, chainFrom.length).parallel()
                .mapMulti((chain, entries) -> measure((int) chain, entries)).toArray());
    }

    /** Adds up the chain's length and hands over the grid entries of its long pieces. */
    private void measure(int chain, LongConsumer longPieces) {
        for (int pos = 0; pos < lastPosition(chain); pos++) {
            int a = pointAt(chain, pos), b = pointAt(chain, pos + 1);
            double meters = distanceMeters(a, b);
            chainMeters[chain] += meters;
            if (meters < LONG_PIECE_METERS) continue;
            int piece = pos == 0 ? pointCount() + chain : a;
            int steps = (int) Math.ceil(meters / PIECE_STEP_METERS);
            long last = -1;
            for (int step = 0; step <= steps; step++) {
                double share = (double) step / steps;
                long entry = CellGrid.entry(lat(a) + share * (lat(b) - lat(a)),
                        lon(a) + share * (lon(b) - lon(a)), piece);
                if (entry != last) longPieces.accept(entry);
                last = entry;
            }
        }
    }

    /** A place on a chain between the points at position and position + 1, share of the way to the second. */
    record Passing(int chain, int position, double share, double distanceMeters) {
    }

    private record Chain(int from, int to, int[] innerNodes, byte kind) {
    }

    /** Each node's neighbours: node n's are neighbours[start[n] .. start[n + 1]), over track of the slot's kind. */
    private record Neighbours(int[] start, int[] neighbours, byte[] kind) {
    }

    /**
     * The graph of the nodes' positions and the track pieces between them, each one (a << 32 | b) with a < b: the
     * pieces of each {@link Kind} in its order, a piece in one kind only. Nodes with other than two neighbours become
     * junctions, so do nodes between pieces of two kinds, and one node of each ring of track without any.
     */
    static Track of(int[] nodeLatE7, int[] nodeLonE7, long[]... edgesByKind) {
        if (edgesByKind.length > Kind.ALL.length) throw new IllegalArgumentException("More edge kinds than kinds");
        int nodeCount = nodeLatE7.length;
        Neighbours graph = neighbours(nodeCount, edgesByKind);
        int[] neighbourStart = graph.start;
        boolean[] junction = new boolean[nodeCount];
        for (int n = 0; n < nodeCount; n++) {
            int first = neighbourStart[n];
            junction[n] = neighbourStart[n + 1] - first != 2 || graph.kind[first] != graph.kind[first + 1];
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

    private static Neighbours neighbours(int nodeCount, long[][] edgesByKind) {
        int[] start = new int[nodeCount + 1];
        for (long[] edges : edgesByKind) {
            for (long edge : edges) {
                start[(int) (edge >>> Integer.SIZE) + 1]++;
                start[(int) edge + 1]++;
            }
        }
        for (int n = 0; n < nodeCount; n++) start[n + 1] += start[n];
        int[] filled = Arrays.copyOf(start, nodeCount);
        int[] neighbours = new int[start[nodeCount]];
        byte[] kind = new byte[neighbours.length];
        for (byte k = 0; k < edgesByKind.length; k++) {
            for (long edge : edgesByKind[k]) {
                int a = (int) (edge >>> Integer.SIZE), b = (int) edge;
                kind[filled[a]] = k;
                neighbours[filled[a]++] = b;
                kind[filled[b]] = k;
                neighbours[filled[b]++] = a;
            }
        }
        return new Neighbours(start, neighbours, kind);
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
        return new Chain(start, node, inner.build().toArray(), graph.kind[firstSlot]);
    }

    /** Numbers the junctions first, in node order, then each chain's inner nodes. */
    private static Track fromChains(int[] nodeLatE7, int[] nodeLonE7, boolean[] junction, List<Chain> chains) {
        int[] pointOf = new int[junction.length];
        int points = 0;
        for (int n = 0; n < junction.length; n++) {
            if (junction[n]) pointOf[n] = points++;
        }
        int[] chainFrom = new int[chains.size()];
        int[] chainTo = new int[chains.size()];
        int[] chainPointStart = new int[chains.size() + 1];
        byte[] chainKind = new byte[chains.size()];
        chainPointStart[0] = points;
        for (int c = 0; c < chains.size(); c++) {
            Chain chain = chains.get(c);
            chainFrom[c] = pointOf[chain.from];
            chainTo[c] = pointOf[chain.to];
            for (int n : chain.innerNodes) pointOf[n] = points++;
            chainPointStart[c + 1] = points;
            chainKind[c] = chain.kind;
        }
        int[] latE7 = new int[points];
        int[] lonE7 = new int[points];
        for (int n = 0; n < junction.length; n++) {
            latE7[pointOf[n]] = nodeLatE7[n];
            lonE7[pointOf[n]] = nodeLonE7[n];
        }
        return new Track(latE7, lonE7, chainFrom, chainTo, chainPointStart, chainKind);
    }

    static TrackNetwork read(Path file) throws IOException {
        try (BinaryBlocks.Reader reader = new BinaryBlocks.Reader(file, FORMAT_VERSION)) {
            TrackNetwork network = new TrackNetwork(new Track(reader.ints(), reader.ints(), reader.ints(),
                    reader.ints(), reader.ints(), reader.bytes()));
            reader.checkAllRead();
            BuildInfo.log(file, reader.hash());
            return network;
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
    int positionOf(int chain, int innerPoint) {
        return innerPoint - chainPointStart[chain] + 1;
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

    Kind kind(int chain) {
        return Kind.ALL[chainKind[chain]];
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
        pointGrid.anyNear(lat, lon, radiusMeters, p -> {
            if (distanceMeters(lat, lon, p) <= radiusMeters) action.accept(p);
            return false;
        });
    }

    boolean hasPointNear(double lat, double lon, double radiusMeters) {
        return pointGrid.anyNear(lat, lon, radiusMeters, p -> distanceMeters(lat, lon, p) <= radiusMeters);
    }

    /**
     * Where long pieces of track pass within radiusMeters of the position though neither of their ends lies so near
     * (#368): the track that {@link #forEachPointNear} misses.
     */
    List<Passing> passingsBetweenPoints(double lat, double lon, double radiusMeters) {
        IntStream.Builder pieces = IntStream.builder();
        longPieceGrid.forEachNear(lat, lon, radiusMeters + PIECE_STEP_METERS / 2, pieces::add);
        return pieces.build().distinct().mapToObj(piece -> passing(piece, lat, lon))
                .filter(passing -> passing.distanceMeters <= radiusMeters)
                .filter(passing -> distanceMeters(lat, lon, pointAt(passing.chain, passing.position)) > radiusMeters
                        && distanceMeters(lat, lon, pointAt(passing.chain, passing.position + 1)) > radiusMeters)
                .toList();
    }

    private Passing passing(int piece, double lat, double lon) {
        boolean first = piece >= pointCount();
        int chain = first ? piece - pointCount() : chainOf(piece);
        int position = first ? 0 : positionOf(chain, piece);
        int a = pointAt(chain, position), b = pointAt(chain, position + 1);
        double lonScale = Math.cos(Math.toRadians(lat));
        double share = Coordinates.shareAlongSegment(lon * lonScale, lat, lon(a) * lonScale, lat(a),
                lon(b) * lonScale, lat(b));
        double meters = Coordinates.distanceMeters(lat, lon, lat(a) + share * (lat(b) - lat(a)),
                lon(a) + share * (lon(b) - lon(a)));
        return new Passing(chain, position, share, meters);
    }

    private double distanceMeters(double lat, double lon, int point) {
        return Coordinates.distanceMeters(lat, lon, lat(point), lon(point));
    }
}

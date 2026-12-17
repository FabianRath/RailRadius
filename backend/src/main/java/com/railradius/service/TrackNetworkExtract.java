package com.railradius.service;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.LongStream;

/**
 * Builds the {@link TrackNetwork} file from OSM extracts (#110), run by scripts/rail-tracks.sh. Two passes over each
 * extract: the running track's ways, then the positions of their nodes. OSM node IDs are the same in every extract,
 * so extracts of neighbouring countries join at the border.
 */
@Slf4j
public final class TrackNetworkExtract {

    private static final String RAILWAY = "railway";
    // Rail with its service track (sidings, yards, crossovers), which the rail tiles leave out: it links a station's
    // platforms to the line, so a train can be followed into the station
    private static final Set<String> RUNNING_TRACK = Set.of("rail", "narrow_gauge");
    // The other kinds of track (TrackNetwork.Kind) only as running track: a light rail siding or crossover can join a
    // main line to a branch beside it (Hamburg-Eidelstedt: 181 m to the AKN), and a short piece costs little more
    // however its kind is weighted
    private static final Map<String, TrackNetwork.Kind> RUNNING_ONLY = Map.of(
            "light_rail", TrackNetwork.Kind.LIGHT_RAIL,
            "tram", TrackNetwork.Kind.TRAM,
            "subway", TrackNetwork.Kind.SUBWAY);
    // A main or branch line under construction, as the rail tiles draw it (#129); not a new tram or metro line
    private static final String CONSTRUCTION = "construction";
    private static final Set<String> CONSTRUCTION_OF = Set.of("rail", "narrow_gauge");
    private static final Set<String> CONSTRUCTION_USAGE = Set.of("main", "branch");
    private static final String USAGE = "usage";
    private static final String SERVICE = "service";
    private static final String PART_SUFFIX = ".part";

    private TrackNetworkExtract() {
    }

    /** Arguments: the network file to write, then one or more .osm.pbf extracts. */
    public static void main(String[] args) throws IOException {
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: TrackNetworkExtract <network file> <extract.osm.pbf>...");
        }
        List<Path> extracts = Arrays.stream(args, 1, args.length).map(Path::of).toList();
        long startMs = System.currentTimeMillis();
        TrackNetwork network = extract(extracts);
        Path file = Path.of(args[0]);
        Path part = file.resolveSibling(file.getFileName() + PART_SUFFIX);
        byte[] hash = hash(extracts);
        network.write(part, hash);
        // A start never reads half a network
        Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        BuildInfo.write(file, hash, extracts);
        log.info("Track network: {} points, {} junctions, {} chains from {} extracts in {} s", network.pointCount(),
                network.junctionCount(), network.chainCount(), extracts.size(),
                (System.currentTimeMillis() - startMs) / 1000);
    }

    static TrackNetwork extract(List<Path> extracts) throws IOException {
        TrackNetwork.Kind[] kinds = TrackNetwork.Kind.values();
        List<List<long[]>> waysByKind = Arrays.stream(kinds).<List<long[]>>map(kind -> new ArrayList<>()).toList();
        for (Path extract : extracts) {
            OsmPbfReader.readWays(extract, RAILWAY, (id, nodeIds, tags) ->
                    kindOf(tags).ifPresent(kind -> waysByKind.get(kind.ordinal()).add(nodeIds)));
        }
        long[] nodeIds = waysByKind.stream().flatMap(List::stream).flatMapToLong(Arrays::stream)
                .sorted().distinct().toArray();
        int[] latE7 = new int[nodeIds.length];
        int[] lonE7 = new int[nodeIds.length];
        boolean[] found = new boolean[nodeIds.length];
        for (Path extract : extracts) {
            OsmPbfReader.readNodes(extract, (id, lat, lon) -> {
                int node = Arrays.binarySearch(nodeIds, id);
                if (node < 0) return;
                latE7[node] = lat;
                lonE7[node] = lon;
                found[node] = true;
            });
        }
        // A way can name a node its extract lacks; such nodes are left out with their edges
        int[] vertexOf = new int[nodeIds.length];
        int vertexCount = 0;
        for (int node = 0; node < nodeIds.length; node++) {
            vertexOf[node] = found[node] ? vertexCount++ : -1;
            if (found[node]) {
                latE7[vertexOf[node]] = latE7[node];
                lonE7[vertexOf[node]] = lonE7[node];
            }
        }
        // A piece of two kinds is of the cheaper one
        long[][] edgesByKind = new long[kinds.length][];
        long[] cheaperEdges = new long[0];
        for (int k = 0; k < kinds.length; k++) {
            long[] cheaper = cheaperEdges;
            edgesByKind[k] = edges(waysByKind.get(k), nodeIds, vertexOf)
                    .filter(edge -> Arrays.binarySearch(cheaper, edge) < 0).toArray();
            cheaperEdges = LongStream.concat(Arrays.stream(cheaper), Arrays.stream(edgesByKind[k])).sorted().toArray();
        }
        log.info("Ways by kind {}, {} nodes, {} not in the extracts",
                Arrays.stream(kinds).map(kind -> kind + " " + waysByKind.get(kind.ordinal()).size()).toList(),
                nodeIds.length, nodeIds.length - vertexCount);
        return TrackNetwork.of(Arrays.copyOf(latE7, vertexCount), Arrays.copyOf(lonE7, vertexCount), edgesByKind);
    }

    private static Optional<TrackNetwork.Kind> kindOf(Map<String, String> tags) {
        String railway = tags.get(RAILWAY);
        if (RUNNING_TRACK.contains(railway)) return Optional.of(TrackNetwork.Kind.RAIL);
        if (tags.containsKey(SERVICE)) return Optional.empty();
        if (CONSTRUCTION.equals(railway)) {
            boolean line = CONSTRUCTION_OF.contains(tags.getOrDefault(CONSTRUCTION, ""))
                    && CONSTRUCTION_USAGE.contains(tags.getOrDefault(USAGE, ""));
            return line ? Optional.of(TrackNetwork.Kind.CONSTRUCTION) : Optional.empty();
        }
        return Optional.ofNullable(RUNNING_ONLY.get(railway));
    }

    /** The ways' track pieces, each once and in ascending order. */
    private static LongStream edges(List<long[]> ways, long[] nodeIds, int[] vertexOf) {
        return ways.stream().flatMapToLong(way -> edges(way, nodeIds, vertexOf)).sorted().distinct();
    }

    /** The way's track pieces as (a << 32 | b) with a < b, so the same piece from two extracts is one edge. */
    private static LongStream edges(long[] way, long[] nodeIds, int[] vertexOf) {
        LongStream.Builder edges = LongStream.builder();
        for (int i = 1; i < way.length; i++) {
            int a = vertexOf[Arrays.binarySearch(nodeIds, way[i - 1])];
            int b = vertexOf[Arrays.binarySearch(nodeIds, way[i])];
            if (a < 0 || b < 0 || a == b) continue;
            edges.add((long) Math.min(a, b) << Integer.SIZE | Math.max(a, b));
        }
        return edges.build();
    }

    /** Names the extracts by file name and size, so a network shows which downloads it was built from. */
    private static byte[] hash(List<Path> extracts) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Path extract : extracts) {
                String line = extract.getFileName() + ":" + Files.size(extract) + "\n";
                digest.update(line.getBytes(StandardCharsets.UTF_8));
            }
            return digest.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("The JDK has no SHA-256", e);
        }
    }
}

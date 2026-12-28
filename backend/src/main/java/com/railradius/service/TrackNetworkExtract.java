package com.railradius.service;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Builds the {@link TrackNetwork} file from OSM extracts (#110), run by scripts/rail-tracks.sh. Two passes over each
 * extract: the running track's ways, then the positions of their nodes. OSM node IDs are the same in every extract,
 * so extracts of neighbouring countries join at the border. Of the planet only the ways that touch a region we have
 * feeds of are taken ({@link TrackRegions}), each whole, as a cut of the planet by the regions' boxes would hold them.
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
    // Below every edge, so it sorts first
    private static final long NO_EDGE = -1;
    private static final String PART_SUFFIX = ".part";

    private TrackNetworkExtract() {
    }

    /** An extract to take the track from, only that of the regions if there are any. */
    record Source(Path extract, Optional<Path> regions) {

        private static final String REGIONS_SEPARATOR = "@";

        static Source of(String argument) {
            int at = argument.lastIndexOf(REGIONS_SEPARATOR);
            return at < 0 ? new Source(Path.of(argument), Optional.empty())
                    : new Source(Path.of(argument.substring(0, at)), Optional.of(Path.of(argument.substring(at + 1))));
        }

        Stream<Path> files() {
            return Stream.concat(Stream.of(extract), regions.stream());
        }
    }

    /**
     * Arguments: the network file to write, then one or more .osm.pbf extracts, each followed by @ and a region file if
     * only its track in those regions counts. Does nothing when the network was built from the same.
     */
    public static void main(String[] args) throws IOException {
        if (args.length < 2) {
            throw new IllegalArgumentException(
                    "Usage: TrackNetworkExtract <network file> <extract.osm.pbf>[@<regions.txt>]...");
        }
        List<Source> sources = Arrays.stream(args, 1, args.length).map(Source::of).toList();
        Path file = Path.of(args[0]);
        try (var _ = BuildLock.hold(file)) {
            build(file, sources);
        }
    }

    private static void build(Path file, List<Source> sources) throws IOException {
        List<Path> inputs = sources.stream().flatMap(Source::files).toList();
        BuildStamp stamp = BuildStamp.of(TrackNetworkExtract.class).files(inputs);
        List<Path> files = List.of(file, BuildInfo.fileOf(file));
        if (stamp.isOf(files, LocalDate.now())) {
            log.info("Track network in {} is up to date", file);
            return;
        }
        long startMs = System.currentTimeMillis();
        TrackNetwork.Track track = extract(sources);
        Path part = file.resolveSibling(file.getFileName() + PART_SUFFIX);
        byte[] hash = hash(inputs);
        track.write(part, hash);
        // A start never reads half a network
        Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        BuildInfo.write(file, hash, inputs);
        stamp.write(files, LocalDate.MAX);
        log.info("Track network: {} points, {} junctions, {} chains from {} extracts in {} s", track.latE7().length,
                track.junctionCount(), track.chainFrom().length, sources.size(),
                (System.currentTimeMillis() - startMs) / 1000);
    }

    static TrackNetwork.Track extract(List<Source> sources) throws IOException {
        TrackNetwork.Kind[] kinds = TrackNetwork.Kind.values();
        List<List<long[]>> waysByKind = emptyLists();
        List<NodePositions> positions = new ArrayList<>();
        for (Source source : sources) positions.add(read(source, waysByKind));
        NodePositions nodes = NodePositions.of(positions.stream().map(NodePositions::nodeIds).toList());
        // An extract's position of a node counts before those of the extracts in front of it: they may be of another day
        positions.forEach(nodes::fillFrom);
        // A way can name a node its extract lacks; such nodes are left out with their edges
        int nodeCount = nodes.nodeIds().length;
        int[] vertexOf = new int[nodeCount];
        int[] latE7 = new int[nodeCount];
        int[] lonE7 = new int[nodeCount];
        int vertexCount = 0;
        for (int node = 0; node < nodeCount; node++) {
            if (!nodes.found()[node]) continue;
            latE7[vertexCount] = nodes.latE7()[node];
            lonE7[vertexCount] = nodes.lonE7()[node];
            vertexOf[node] = vertexCount++;
        }
        // A piece of two kinds is of the cheaper one
        List<long[]> edgesByKind = new ArrayList<>();
        for (List<long[]> ways : waysByKind) {
            edgesByKind.add(Arrays.stream(edges(ways, nodes, vertexOf)).parallel().filter(edge ->
                    edgesByKind.stream().noneMatch(cheaper -> Arrays.binarySearch(cheaper, edge) >= 0)).toArray());
        }
        log.info("Ways by kind {}, {} nodes, {} not in the extracts",
                Arrays.stream(kinds).map(kind -> kind + " " + waysByKind.get(kind.ordinal()).size()).toList(),
                nodeCount, nodeCount - vertexCount);
        return TrackNetwork.of(Arrays.copyOf(latE7, vertexCount), Arrays.copyOf(lonE7, vertexCount),
                edgesByKind.toArray(long[][]::new));
    }

    /** Adds the nodes of each way of the source's running track to its kind's list and returns their positions. */
    private static NodePositions read(Source source, List<List<long[]>> waysByKind) throws IOException {
        List<List<long[]>> ways = emptyLists();
        OsmPbfReader.readWays(source.extract, RAILWAY, (id, nodeIds, tags) ->
                kindOf(tags).ifPresent(kind -> ways.get(kind.ordinal()).add(nodeIds)));
        NodePositions nodes = NodePositions.of(ways.stream().flatMap(List::stream).toList());
        nodes.read(source.extract);
        if (source.regions.isPresent()) {
            TrackRegions regions = TrackRegions.read(source.regions.get());
            ways.replaceAll(ofKind -> ofKind.parallelStream().filter(way -> touches(way, nodes, regions)).toList());
        }
        for (int k = 0; k < ways.size(); k++) waysByKind.get(k).addAll(ways.get(k));
        return source.regions.isEmpty() ? nodes : nodes.only(ways.stream().flatMap(List::stream).toList());
    }

    private static boolean touches(long[] way, NodePositions nodes, TrackRegions regions) {
        return Arrays.stream(way).map(nodes::indexOf)
                .anyMatch(node -> node >= 0 && regions.contain(nodes.latE7()[(int) node], nodes.lonE7()[(int) node]));
    }

    private static List<List<long[]>> emptyLists() {
        return new ArrayList<>(Arrays.stream(TrackNetwork.Kind.values())
                .<List<long[]>>map(kind -> new ArrayList<>()).toList());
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

    /**
     * The ways' track pieces, each once and in ascending order, as (a << 32 | b) with a < b, so the same piece from
     * two extracts is one edge.
     */
    private static long[] edges(List<long[]> ways, NodePositions nodes, int[] vertexOf) {
        int[] start = new int[ways.size() + 1];
        for (int w = 0; w < ways.size(); w++) start[w + 1] = start[w] + Math.max(0, ways.get(w).length - 1);
        long[] edges = new long[start[ways.size()]];
        IntStream.range(0, ways.size()).parallel().forEach(w -> {
            long[] way = ways.get(w);
            int from = way.length == 0 ? -1 : nodes.indexOf(way[0]);
            for (int i = 1; i < way.length; i++) {
                int to = nodes.indexOf(way[i]);
                edges[start[w] + i - 1] = from < 0 || to < 0 || from == to ? NO_EDGE
                        : (long) vertexOf[Math.min(from, to)] << Integer.SIZE | vertexOf[Math.max(from, to)];
                from = to;
            }
        });
        long[] distinct = NodePositions.distinctSorted(edges);
        return distinct.length > 0 && distinct[0] == NO_EDGE ? Arrays.copyOfRange(distinct, 1, distinct.length)
                : distinct;
    }

    /** Names the inputs by file name and size, so a network shows which downloads it was built from. */
    private static byte[] hash(List<Path> inputs) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Path input : inputs) {
                String line = input.getFileName() + ":" + Files.size(input) + "\n";
                digest.update(line.getBytes(StandardCharsets.UTF_8));
            }
            return digest.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("The JDK has no SHA-256", e);
        }
    }
}

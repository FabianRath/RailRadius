package com.railradius.service;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;

/**
 * The OSM train routes (route=train relations) of a rail-only extract with the ways of their track, all that
 * {@link UntimedLinesExtract} takes from OSM. Reading them takes several passes over the extract, and they change only
 * with it, so they are kept next to it ({@code <extract>.routes}): a new store costs no pass.
 *
 * @param routes   in the extract's order
 * @param wayIds   the ways that the routes run on and the extract has, ascending
 * @param wayStart way i's points are wayStart[i] .. wayStart[i + 1]), without those the extract lacks
 */
@Slf4j
record TrainRoutes(List<Route> routes, long[] wayIds, int[] wayStart, int[] latE7, int[] lonE7) {

    /**
     * @param name   its number ("S7"), else its name; null without either
     * @param wayIds the ways of its track
     * @param stops  the stops found in the extract, some without a name
     */
    record Route(String name, String operator, String from, String to, long[] wayIds,
                 List<UntimedLineData.Stop> stops) {
    }

    /** A route as the first pass finds it: its tags and the IDs of its ways and stops. */
    private record Relation(Map<String, String> tags, long[] wayIds, long[] stopIds) {
    }

    private static final String SUFFIX = ".routes";
    private static final String PART_SUFFIX = ".part";
    private static final int FORMAT_VERSION = 1;
    private static final String ROUTE = "route";
    private static final String TRAIN = "train";
    private static final String RAILWAY = "railway";
    private static final String NAME = "name";
    private static final String REF = "ref";
    private static final String OPERATOR = "operator";
    private static final String FROM = "from";
    private static final String TO = "to";
    // stop, stop_entry_only, stop_exit_only; the track is every way member but the platforms
    private static final String STOP_ROLE = "stop";
    private static final String PLATFORM_ROLE = "platform";
    private static final double E7 = 1e7;

    /** The extract's routes as kept next to it, read from it and kept when they are missing or of another extract. */
    static TrainRoutes of(Path extract) throws IOException {
        Path file = fileOf(extract);
        BuildStamp stamp = BuildStamp.of(TrainRoutes.class).files(List.of(extract));
        if (stamp.isOf(List.of(file), LocalDate.now())) return read(file);
        TrainRoutes routes = extract(extract);
        routes.write(file);
        stamp.write(List.of(file), LocalDate.MAX);
        return routes;
    }

    /** A way's points as [longitude, latitude], as GeoJSON has them. */
    double[][] track(int way) {
        double[][] points = new double[wayStart[way + 1] - wayStart[way]][];
        for (int i = 0; i < points.length; i++) {
            points[i] = new double[] {lonE7[wayStart[way] + i] / E7, latE7[wayStart[way] + i] / E7};
        }
        return points;
    }

    private static Path fileOf(Path extract) {
        return extract.resolveSibling(extract.getFileName() + SUFFIX);
    }

    /**
     * Four passes over the extract: the routes, the ways of their track, the positions of their stops and the ways'
     * nodes, then the stops' names.
     */
    static TrainRoutes extract(Path extract) throws IOException {
        List<Relation> relations = relations(extract);
        long[] trackWays = NodePositions.distinctSorted(
                relations.stream().flatMapToLong(relation -> LongStream.of(relation.wayIds)).toArray());
        long[] stopIds = NodePositions.distinctSorted(
                relations.stream().flatMapToLong(relation -> LongStream.of(relation.stopIds)).toArray());
        Map<Long, long[]> wayNodes = new HashMap<>();
        OsmPbfReader.readWays(extract, RAILWAY, (id, nodeIds, tags) -> {
            if (Arrays.binarySearch(trackWays, id) >= 0) wayNodes.put(id, nodeIds);
        });
        List<long[]> nodeIds = new ArrayList<>(wayNodes.values());
        nodeIds.add(stopIds);
        NodePositions positions = NodePositions.of(nodeIds);
        positions.read(extract);
        Map<Long, String> stopNames = new HashMap<>();
        OsmPbfReader.readTaggedNodes(extract, (id, latE7, lonE7, tags) -> {
            if (tags.containsKey(NAME) && Arrays.binarySearch(stopIds, id) >= 0) stopNames.put(id, tags.get(NAME));
        });
        List<Route> routes = new ArrayList<>();
        for (Relation relation : relations) {
            Map<String, String> tags = relation.tags;
            routes.add(new Route(tags.getOrDefault(REF, tags.get(NAME)), tags.get(OPERATOR), tags.get(FROM),
                    tags.get(TO), relation.wayIds, LongStream.of(relation.stopIds)
                            .filter(id -> positions.indexOf(id) >= 0)
                            .mapToObj(id -> stop(id, stopNames.get(id), positions.latE7()[positions.indexOf(id)],
                                    positions.lonE7()[positions.indexOf(id)]))
                            .toList()));
        }
        return withTrack(routes, wayNodes, positions);
    }

    private static List<Relation> relations(Path extract) throws IOException {
        List<Relation> relations = new ArrayList<>();
        OsmPbfReader.readRelations(extract, ROUTE, TRAIN, (members, tags) -> relations.add(new Relation(tags,
                members.stream()
                        .filter(m -> m.type() == OsmPbfReader.MemberType.WAY && !m.role().startsWith(PLATFORM_ROLE))
                        .mapToLong(OsmPbfReader.Member::id).toArray(),
                members.stream()
                        .filter(m -> m.type() == OsmPbfReader.MemberType.NODE && m.role().startsWith(STOP_ROLE))
                        .mapToLong(OsmPbfReader.Member::id).toArray())));
        return relations;
    }

    private static TrainRoutes withTrack(List<Route> routes, Map<Long, long[]> wayNodes, NodePositions positions) {
        long[] wayIds = wayNodes.keySet().stream().mapToLong(Long::longValue).sorted().toArray();
        int[] wayStart = new int[wayIds.length + 1];
        int[] latE7 = new int[wayNodes.values().stream().mapToInt(nodes -> nodes.length).sum()];
        int[] lonE7 = new int[latE7.length];
        int points = 0;
        for (int way = 0; way < wayIds.length; way++) {
            for (long node : wayNodes.get(wayIds[way])) {
                int index = positions.indexOf(node);
                if (index < 0) continue;
                latE7[points] = positions.latE7()[index];
                lonE7[points++] = positions.lonE7()[index];
            }
            wayStart[way + 1] = points;
        }
        return new TrainRoutes(routes, wayIds, wayStart, Arrays.copyOf(latE7, points), Arrays.copyOf(lonE7, points));
    }

    private static UntimedLineData.Stop stop(long id, String name, int latE7, int lonE7) {
        return new UntimedLineData.Stop(id, name, latE7 / E7, lonE7 / E7);
    }

    private void write(Path file) throws IOException {
        StringTable strings = new StringTable();
        int[][] texts = new int[4][routes.size()];
        int[] routeWayStart = new int[routes.size() + 1];
        int[] routeStopStart = new int[routes.size() + 1];
        for (int i = 0; i < routes.size(); i++) {
            Route route = routes.get(i);
            texts[0][i] = strings.index(route.name());
            texts[1][i] = strings.index(route.operator());
            texts[2][i] = strings.index(route.from());
            texts[3][i] = strings.index(route.to());
            routeWayStart[i + 1] = routeWayStart[i] + route.wayIds().length;
            routeStopStart[i + 1] = routeStopStart[i] + route.stops().size();
        }
        List<UntimedLineData.Stop> stops = routes.stream().flatMap(route -> route.stops().stream()).toList();
        int[] stopNames = stops.stream().mapToInt(stop -> strings.index(stop.name())).toArray();
        Path part = file.resolveSibling(file.getFileName() + PART_SUFFIX);
        try (BinaryBlocks.Writer out = new BinaryBlocks.Writer(part, FORMAT_VERSION,
                new byte[BinaryBlocks.HASH_BYTES])) {
            strings.writeTo(out);
            for (int[] column : texts) out.ints(column);
            out.ints(routeWayStart);
            out.longs(routes.stream().flatMapToLong(route -> LongStream.of(route.wayIds())).toArray());
            out.ints(routeStopStart);
            out.longs(stops.stream().mapToLong(UntimedLineData.Stop::osmId).toArray());
            out.ints(stopNames);
            out.ints(stops.stream().mapToInt(stop -> (int) Math.round(stop.latitude() * E7)).toArray());
            out.ints(stops.stream().mapToInt(stop -> (int) Math.round(stop.longitude() * E7)).toArray());
            out.longs(wayIds);
            out.ints(wayStart);
            out.ints(latE7);
            out.ints(lonE7);
        }
        Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static TrainRoutes read(Path file) throws IOException {
        try (BinaryBlocks.Reader in = new BinaryBlocks.Reader(file, FORMAT_VERSION)) {
            String[] strings = StringTable.readFrom(in);
            int[] names = in.ints(), operators = in.ints(), from = in.ints(), to = in.ints();
            int[] routeWayStart = in.ints();
            long[] routeWays = in.longs();
            int[] routeStopStart = in.ints();
            long[] stopIds = in.longs();
            int[] stopNames = in.ints(), stopLatE7 = in.ints(), stopLonE7 = in.ints();
            List<Route> routes = new ArrayList<>(names.length);
            for (int i = 0; i < names.length; i++) {
                List<UntimedLineData.Stop> stops = new ArrayList<>();
                for (int s = routeStopStart[i]; s < routeStopStart[i + 1]; s++) {
                    stops.add(stop(stopIds[s], StringTable.at(strings, stopNames[s]), stopLatE7[s], stopLonE7[s]));
                }
                routes.add(new Route(StringTable.at(strings, names[i]), StringTable.at(strings, operators[i]),
                        StringTable.at(strings, from[i]), StringTable.at(strings, to[i]),
                        Arrays.copyOfRange(routeWays, routeWayStart[i], routeWayStart[i + 1]), stops));
            }
            TrainRoutes result = new TrainRoutes(routes, in.longs(), in.ints(), in.ints(), in.ints());
            in.checkAllRead();
            return result;
        }
    }
}

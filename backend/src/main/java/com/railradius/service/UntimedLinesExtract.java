package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.Coordinates;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import java.util.stream.Stream;

/**
 * Writes the rail lines without timetable twice: their track as GeoJSON, which scripts/rail-tiles.sh puts into the
 * rail tiles' {@code untimed} layer (#247), and their stops as {@link UntimedLineData}, which the network reach rides
 * (#297). They are the OSM train routes (route=train relations) that no served feed covers. A route is covered when at
 * least half of its stops lie at a station of the store; its track is then never drawn, also where an uncovered route
 * shares it. Routes without a stop on the map are left out: nothing tells whether a feed runs them. Four passes over
 * the rail-only extract: the routes, the ways of their track, the positions of their stops and the ways' nodes, then
 * the stops' names.
 */
@Slf4j
public final class UntimedLinesExtract {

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
    // GTFS puts a station at one point, OSM a stop position on each track: in a large station they lie a few hundred
    // metres apart
    private static final double STOP_MATCH_METERS = 300;
    // Wider than STOP_MATCH_METERS in longitude up to 70° north, so the cells around a stop hold every station in
    // reach
    private static final double GRID_CELL_DEG = 0.01;
    // Half, not all: a feed may leave out a halt the OSM route has, or put a station further away than the match
    // distance; a heritage line that only starts at a main line station has most of its stops unserved
    private static final double MIN_COVERED_STOP_SHARE = 0.5;
    private static final double E7 = 1e7;

    private UntimedLinesExtract() {
    }

    /** An OSM train route: its tags, the ways of its track and the stops found in the extract, some without a name. */
    record TrainRoute(Map<String, String> tags, long[] wayIds, List<UntimedLineData.Stop> stops) {}

    /** The ways of the untimed lines by ID, each with the positions of its nodes, and the lines with their stops. */
    record UntimedRoutes(Map<Long, List<Position>> track, UntimedLineData lines) {}

    record Position(double latitude, double longitude) {}

    /** Arguments: the store file, the GeoJSON file and the line file to write, the rail-only .osm.pbf extract. */
    public static void main(String[] args) throws IOException {
        if (args.length != 4) {
            throw new IllegalArgumentException(
                    "Usage: UntimedLinesExtract <store file> <track.geojson> <lines.json> <extract>");
        }
        Path store = Path.of(args[0]);
        Path lineFile = Path.of(args[2]);
        Path extract = Path.of(args[3]);
        UntimedRoutes untimed = extract(extract, BinaryCacheStore.readStations(store));
        JsonFiles.write(JsonMapper.builder().build().writer(), featureCollection(untimed.track().values()),
                Path.of(args[1]));
        untimed.lines().write(lineFile);
        BuildInfo.write(lineFile, JsonFiles.contentHash(lineFile), List.of(store, extract));
        log.info("Untimed lines: {} ways in {}, {} lines with {} stops in {}", untimed.track().size(), args[1],
                untimed.lines().lines().size(), untimed.lines().stops().size(), lineFile);
    }

    static UntimedRoutes extract(Path extract, List<Station> stations) throws IOException {
        List<Map<String, String>> routeTags = new ArrayList<>();
        List<long[]> routeWays = new ArrayList<>();
        List<long[]> routeStops = new ArrayList<>();
        OsmPbfReader.readRelations(extract, ROUTE, TRAIN, (members, tags) -> {
            routeTags.add(tags);
            routeWays.add(members.stream()
                    .filter(m -> m.type() == OsmPbfReader.MemberType.WAY && !m.role().startsWith(PLATFORM_ROLE))
                    .mapToLong(OsmPbfReader.Member::id).toArray());
            routeStops.add(members.stream()
                    .filter(m -> m.type() == OsmPbfReader.MemberType.NODE && m.role().startsWith(STOP_ROLE))
                    .mapToLong(OsmPbfReader.Member::id).toArray());
        });
        long[] wayIds = routeWays.stream().flatMapToLong(Arrays::stream).sorted().distinct().toArray();
        Map<Long, long[]> wayNodes = new HashMap<>();
        OsmPbfReader.readWays(extract, RAILWAY, (id, nodeIds, tags) -> {
            if (Arrays.binarySearch(wayIds, id) >= 0) wayNodes.put(id, nodeIds);
        });
        long[] nodeIds = Stream.concat(routeStops.stream(), wayNodes.values().stream())
                .flatMapToLong(Arrays::stream).sorted().distinct().toArray();
        Map<Long, Position> positions = positions(extract, nodeIds);
        Map<Long, String> stopNames = names(extract,
                routeStops.stream().flatMapToLong(Arrays::stream).sorted().distinct().toArray());
        List<TrainRoute> routes = new ArrayList<>();
        for (int i = 0; i < routeWays.size(); i++) {
            routes.add(new TrainRoute(routeTags.get(i), routeWays.get(i), LongStream.of(routeStops.get(i))
                    .filter(positions::containsKey)
                    .mapToObj(id -> new UntimedLineData.Stop(id, stopNames.get(id), positions.get(id).latitude(),
                            positions.get(id).longitude()))
                    .toList()));
        }
        Map<Boolean, List<TrainRoute>> byCovered = byCovered(routes, stations);
        Map<Long, List<Position>> lines = new HashMap<>();
        for (long wayId : untimedWayIds(byCovered)) {
            long[] nodes = wayNodes.get(wayId);
            if (nodes == null) continue;
            List<Position> line = LongStream.of(nodes).mapToObj(positions::get).filter(Objects::nonNull).toList();
            if (line.size() > 1) lines.put(wayId, line);
        }
        log.info("Train routes: {}, of them {} without a stop in the extract", routes.size(),
                routes.stream().filter(route -> route.stops().isEmpty()).count());
        return new UntimedRoutes(lines, lineData(byCovered.get(false)));
    }

    /** The routes with stops by whether the stations cover them. */
    static Map<Boolean, List<TrainRoute>> byCovered(List<TrainRoute> routes, List<Station> stations) {
        PointGrid<Station> grid = new PointGrid<>(stations.stream()
                .filter(station -> station.getLatitude() != null && station.getLongitude() != null).toList(),
                GRID_CELL_DEG, Station::getLatitude, Station::getLongitude);
        return routes.stream().filter(route -> !route.stops().isEmpty()).collect(Collectors.partitioningBy(route -> {
            long servedStops = route.stops().stream().filter(stop -> served(stop, grid)).count();
            boolean covered = servedStops >= MIN_COVERED_STOP_SHARE * route.stops().size();
            if (!covered) log.debug("Untimed: {} ({} of {} stops served)", route.tags().get(NAME), servedStops,
                    route.stops().size());
            return covered;
        }));
    }

    /** The ways of the routes no station covers, without those that a covered route also runs on. */
    static Set<Long> untimedWayIds(Map<Boolean, List<TrainRoute>> byCovered) {
        Set<Long> untimed = wayIds(byCovered.get(false));
        untimed.removeAll(wayIds(byCovered.get(true)));
        return untimed;
    }

    private static Set<Long> wayIds(List<TrainRoute> routes) {
        return routes.stream().flatMapToLong(route -> LongStream.of(route.wayIds())).boxed()
                .collect(Collectors.toCollection(HashSet::new));
    }

    /**
     * The routes with their named stops: a stop without a name can't be shown as a station, nor joined to a served
     * one, so the line passes it. A route left with fewer than two stops joins nothing.
     */
    static UntimedLineData lineData(List<TrainRoute> routes) {
        List<UntimedLineData.Stop> stops = new ArrayList<>();
        Map<Long, Integer> stopIndexes = new HashMap<>();
        List<UntimedLineData.Line> lines = new ArrayList<>();
        for (TrainRoute route : routes) {
            List<UntimedLineData.Stop> named = route.stops().stream().filter(stop -> stop.name() != null).toList();
            if (named.size() < 2) continue;
            List<Integer> lineStops = new ArrayList<>();
            for (UntimedLineData.Stop stop : named) {
                lineStops.add(stopIndexes.computeIfAbsent(stop.osmId(), id -> {
                    stops.add(stop);
                    return stops.size() - 1;
                }));
            }
            Map<String, String> tags = route.tags();
            lines.add(new UntimedLineData.Line(tags.getOrDefault(REF, tags.get(NAME)), tags.get(OPERATOR),
                    tags.get(FROM), tags.get(TO), lineStops));
        }
        return new UntimedLineData(stops, lines);
    }

    private static boolean served(UntimedLineData.Stop stop, PointGrid<Station> grid) {
        return grid.near(stop.latitude(), stop.longitude()).stream().anyMatch(station -> Coordinates.distanceMeters(
                stop.latitude(), stop.longitude(), station.getLatitude(), station.getLongitude()) <= STOP_MATCH_METERS);
    }

    private static Map<Long, Position> positions(Path extract, long[] nodeIds) throws IOException {
        Map<Long, Position> positions = new HashMap<>();
        OsmPbfReader.readNodes(extract, (id, latE7, lonE7) -> {
            if (Arrays.binarySearch(nodeIds, id) >= 0) positions.put(id, new Position(latE7 / E7, lonE7 / E7));
        });
        return positions;
    }

    private static Map<Long, String> names(Path extract, long[] nodeIds) throws IOException {
        Map<Long, String> names = new HashMap<>();
        OsmPbfReader.readTaggedNodes(extract, (id, latE7, lonE7, tags) -> {
            if (tags.containsKey(NAME) && Arrays.binarySearch(nodeIds, id) >= 0) names.put(id, tags.get(NAME));
        });
        return names;
    }

    /** One LineString without properties per way, so the tiles merge them into as few lines as they can. */
    static Map<String, Object> featureCollection(Iterable<List<Position>> lines) {
        List<Map<String, Object>> features = new ArrayList<>();
        for (List<Position> line : lines) {
            double[][] coordinates = line.stream()
                    .map(position -> new double[] {position.longitude(), position.latitude()})
                    .toArray(double[][]::new);
            features.add(Map.of("type", "Feature", "properties", Map.of(),
                    "geometry", Map.of("type", "LineString", "coordinates", coordinates)));
        }
        return Map.of("type", "FeatureCollection", "features", features);
    }
}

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
import java.util.stream.LongStream;
import java.util.stream.Stream;

/**
 * Writes the rail lines without timetable (#247) as GeoJSON, which scripts/rail-tiles.sh puts into the rail tiles'
 * {@code untimed} layer: the track of the OSM train routes (route=train relations) that no served feed covers. A
 * route is covered when at least half of its stops lie at a station of the store; its track is then never drawn, also
 * where an uncovered route shares it. Routes without a stop on the map are left out: nothing tells whether a feed
 * runs them. Three passes over the rail-only extract: the routes, the ways of their track, then the positions of their
 * stops and the ways' nodes.
 */
@Slf4j
public final class UntimedLinesExtract {

    private static final String ROUTE = "route";
    private static final String TRAIN = "train";
    private static final String RAILWAY = "railway";
    private static final String NAME = "name";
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

    /** An OSM train route: its name, the ways of its track and the positions of the stops found in the extract. */
    record TrainRoute(String name, long[] wayIds, List<Position> stops) {}

    record Position(double latitude, double longitude) {}

    /** Arguments: the store file, the GeoJSON file to write, the rail-only .osm.pbf extract. */
    public static void main(String[] args) throws IOException {
        if (args.length != 3) {
            throw new IllegalArgumentException("Usage: UntimedLinesExtract <store file> <lines.geojson> <extract>");
        }
        List<Station> stations = BinaryCacheStore.readStations(Path.of(args[0]));
        Map<Long, List<Position>> lines = extract(Path.of(args[2]), stations);
        JsonFiles.write(JsonMapper.builder().build().writer(), featureCollection(lines.values()), Path.of(args[1]));
        log.info("Untimed lines: {} ways in {}", lines.size(), args[1]);
    }

    /** The ways of the untimed lines by ID, each with the positions of its nodes. */
    static Map<Long, List<Position>> extract(Path extract, List<Station> stations) throws IOException {
        List<String> routeNames = new ArrayList<>();
        List<long[]> routeWays = new ArrayList<>();
        List<long[]> routeStops = new ArrayList<>();
        OsmPbfReader.readRelations(extract, ROUTE, TRAIN, (members, tags) -> {
            routeNames.add(tags.getOrDefault(NAME, ""));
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
        List<TrainRoute> routes = new ArrayList<>();
        for (int i = 0; i < routeWays.size(); i++) {
            routes.add(new TrainRoute(routeNames.get(i), routeWays.get(i), LongStream.of(routeStops.get(i))
                    .mapToObj(positions::get).filter(Objects::nonNull).toList()));
        }
        Map<Long, List<Position>> lines = new HashMap<>();
        for (long wayId : untimedWayIds(routes, stations)) {
            long[] nodes = wayNodes.get(wayId);
            if (nodes == null) continue;
            List<Position> line = LongStream.of(nodes).mapToObj(positions::get).filter(Objects::nonNull).toList();
            if (line.size() > 1) lines.put(wayId, line);
        }
        log.info("Train routes: {}, of them {} without a stop in the extract", routes.size(),
                routes.stream().filter(route -> route.stops().isEmpty()).count());
        return lines;
    }

    /** The ways of the routes no station covers, without those that a covered route also runs on. */
    static Set<Long> untimedWayIds(List<TrainRoute> routes, List<Station> stations) {
        PointGrid<Station> grid = new PointGrid<>(stations.stream()
                .filter(station -> station.getLatitude() != null && station.getLongitude() != null).toList(),
                GRID_CELL_DEG, Station::getLatitude, Station::getLongitude);
        Set<Long> untimed = new HashSet<>();
        Set<Long> covered = new HashSet<>();
        for (TrainRoute route : routes) {
            if (route.stops().isEmpty()) continue;
            long servedStops = route.stops().stream().filter(stop -> served(stop, grid)).count();
            boolean isCovered = servedStops >= MIN_COVERED_STOP_SHARE * route.stops().size();
            if (!isCovered) log.debug("Untimed: {} ({} of {} stops served)", route.name(), servedStops,
                    route.stops().size());
            Set<Long> ways = isCovered ? covered : untimed;
            for (long wayId : route.wayIds()) ways.add(wayId);
        }
        untimed.removeAll(covered);
        return untimed;
    }

    private static boolean served(Position stop, PointGrid<Station> grid) {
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

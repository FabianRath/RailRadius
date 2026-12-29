package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.ContentVersion;
import com.railradius.util.Coordinates;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

/**
 * Writes the rail lines without timetable twice: their track as GeoJSON, which {@link RailTilesBuild} puts into
 * the rail tiles' {@code untimed} layer (#247), and their stops as {@link UntimedLineData}, which the network reach
 * rides (#297). They are the OSM train routes (route=train relations) that no served feed covers. A route is covered
 * when at least half of its stops lie at a station of the store; its track is then never drawn, also where an uncovered
 * route shares it. Routes without a stop on the map are left out: nothing tells whether a feed runs them. The routes
 * come from {@link TrainRoutes}, so a new store costs no pass over the extract.
 */
@Slf4j
final class UntimedLinesExtract {

    // GTFS puts a station at one point, OSM a stop position on each track: in a large station they lie a few hundred
    // metres apart
    private static final double STOP_MATCH_METERS = 300;
    // Wider than STOP_MATCH_METERS in longitude up to 70° north, so the cells around a stop hold every station in
    // reach
    private static final double GRID_CELL_DEG = 0.01;
    // Half, not all: a feed may leave out a halt the OSM route has, or put a station further away than the match
    // distance; a heritage line that only starts at a main line station has most of its stops unserved
    private static final double MIN_COVERED_STOP_SHARE = 0.5;

    private UntimedLinesExtract() {
    }

    /** The untimed lines: their ways as [longitude, latitude] of each point, and the lines with their stops. */
    record UntimedRoutes(List<double[][]> track, UntimedLineData lines) {}

    /** Brings the GeoJSON file and the line file up to date with the store's stations and the rail-only extract. */
    static void write(Path store, Path extract, Path geoJson, Path lineFile) throws IOException {
        List<Station> stations = BinaryCacheStore.readStations(store).stream()
                .filter(Station::hasCoordinates).toList();
        BuildStamp stamp = BuildStamp.of(UntimedLinesExtract.class).value("stations", positionsVersion(stations))
                .files(List.of(extract));
        List<Path> files = List.of(geoJson, lineFile, BuildInfo.fileOf(lineFile));
        if (stamp.isOf(files, LocalDate.now())) {
            log.info("Untimed lines in {} are up to date", lineFile);
            return;
        }
        UntimedRoutes untimed = untimed(TrainRoutes.of(extract), stations);
        Files.writeString(geoJson, geoJson(untimed.track()));
        untimed.lines().write(lineFile);
        BuildInfo.write(lineFile, ContentVersion.sha256(List.of(lineFile)), List.of(store, extract));
        stamp.write(files, LocalDate.MAX);
        log.info("Untimed lines: {} ways in {}, {} lines with {} stops in {}", untimed.track().size(), geoJson,
                untimed.lines().lines().size(), untimed.lines().stops().size(), lineFile);
    }

    /** All that the lines take from the store: where its stations are, in no order. */
    private static String positionsVersion(List<Station> stations) {
        MessageDigest digest = ContentVersion.digest();
        stations.stream().map(station -> station.getLatitude() + "," + station.getLongitude() + ";").sorted()
                .distinct().forEach(position -> digest.update(position.getBytes(StandardCharsets.UTF_8)));
        return HexFormat.of().formatHex(digest.digest());
    }

    static UntimedRoutes untimed(TrainRoutes routes, List<Station> stations) {
        Map<Boolean, List<TrainRoutes.Route>> byCovered = byCovered(routes.routes(), stations);
        // The lines' order in the file decides how Planetiler joins and numbers them, so another order would give other
        // tiles for the same lines. A hash map of the same keys has the same order in every run
        Map<Long, double[][]> track = new HashMap<>();
        for (long wayId : untimedWayIds(byCovered)) {
            int way = Arrays.binarySearch(routes.wayIds(), wayId);
            if (way < 0) continue;
            double[][] points = routes.track(way);
            if (points.length > 1) track.put(wayId, points);
        }
        log.info("Train routes: {}, of them {} without a stop in the extract", routes.routes().size(),
                routes.routes().stream().filter(route -> route.stops().isEmpty()).count());
        return new UntimedRoutes(List.copyOf(track.values()), lineData(byCovered.get(false)));
    }

    /** The routes with stops by whether the stations cover them. */
    static Map<Boolean, List<TrainRoutes.Route>> byCovered(List<TrainRoutes.Route> routes, List<Station> stations) {
        PointGrid<Station> grid = new PointGrid<>(stations, GRID_CELL_DEG, Station::getLatitude,
                Station::getLongitude);
        return routes.stream().filter(route -> !route.stops().isEmpty()).collect(Collectors.partitioningBy(route -> {
            long servedStops = route.stops().stream().filter(stop -> served(stop, grid)).count();
            boolean covered = servedStops >= MIN_COVERED_STOP_SHARE * route.stops().size();
            if (!covered) log.debug("Untimed: {} ({} of {} stops served)", route.name(), servedStops,
                    route.stops().size());
            return covered;
        }));
    }

    /** The ways of the routes no station covers, without those that a covered route also runs on. */
    static Set<Long> untimedWayIds(Map<Boolean, List<TrainRoutes.Route>> byCovered) {
        Set<Long> untimed = wayIds(byCovered.get(false));
        untimed.removeAll(wayIds(byCovered.get(true)));
        return untimed;
    }

    private static Set<Long> wayIds(List<TrainRoutes.Route> routes) {
        return routes.stream().flatMapToLong(route -> LongStream.of(route.wayIds())).boxed()
                .collect(Collectors.toCollection(HashSet::new));
    }

    /**
     * The routes with their named stops: a stop without a name can't be shown as a station, nor joined to a served
     * one, so the line passes it. A route left with fewer than two stops joins nothing.
     */
    static UntimedLineData lineData(List<TrainRoutes.Route> routes) {
        List<UntimedLineData.Stop> stops = new ArrayList<>();
        Map<Long, Integer> stopIndexes = new HashMap<>();
        List<UntimedLineData.Line> lines = new ArrayList<>();
        for (TrainRoutes.Route route : routes) {
            List<UntimedLineData.Stop> named = route.stops().stream().filter(stop -> stop.name() != null).toList();
            if (named.size() < 2) continue;
            List<Integer> lineStops = new ArrayList<>();
            for (UntimedLineData.Stop stop : named) {
                lineStops.add(stopIndexes.computeIfAbsent(stop.osmId(), id -> {
                    stops.add(stop);
                    return stops.size() - 1;
                }));
            }
            lines.add(new UntimedLineData.Line(route.name(), route.operator(), route.from(), route.to(), lineStops));
        }
        return new UntimedLineData(stops, lines);
    }

    private static boolean served(UntimedLineData.Stop stop, PointGrid<Station> grid) {
        return grid.near(stop.latitude(), stop.longitude()).stream().anyMatch(station -> Coordinates.distanceMeters(
                stop.latitude(), stop.longitude(), station.getLatitude(), station.getLongitude()) <= STOP_MATCH_METERS);
    }

    /**
     * A GeoJSON feature collection with one LineString without properties per way, so the tiles merge them into as few
     * lines as they can. Put together on several threads: as objects for Jackson, the world's 2.6 million points took
     * longer than all else that a new store asks for here.
     */
    static String geoJson(List<double[][]> lines) {
        return lines.parallelStream().map(UntimedLinesExtract::feature).collect(Collectors.joining(",",
                "{\"type\":\"FeatureCollection\",\"features\":[", "]}"));
    }

    private static String feature(double[][] line) {
        StringBuilder feature = new StringBuilder(
                "{\"type\":\"Feature\",\"properties\":{},\"geometry\":{\"type\":\"LineString\",\"coordinates\":[");
        for (int i = 0; i < line.length; i++) {
            if (i > 0) feature.append(',');
            feature.append('[').append(line[i][0]).append(',').append(line[i][1]).append(']');
        }
        return feature.append("]}}").toString();
    }
}

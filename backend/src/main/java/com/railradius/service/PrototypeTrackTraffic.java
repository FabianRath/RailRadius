package com.railradius.service;

import com.railradius.dto.AdminNetworkGraph.ConnectionEdge;
import com.railradius.dto.AdminNetworkGraph.StationNode;
import com.railradius.dto.AdminNetworkGraph.Stretch;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

/**
 * PROTOTYPE of the rail landscape, not for merging: trains per day on each stretch of physical track. Every connection
 * is routed along the tracks and cut at each station it passes, so expresses add to the line they really use.
 */
final class PrototypeTrackTraffic {

    private static final double CELL_DEG = 0.01;
    private static final double PASSING_METERS = 300;
    // Finer than the terrain grid; keeps Europe's answer to a few MB
    private static final double POINT_DISTANCE_DEG = 0.003;
    private static final double METERS_PER_DEG = 111_195;

    private final List<StationNode> stations;
    private final Map<Long, List<Integer>> stationsByCell = new HashMap<>();

    private PrototypeTrackTraffic(List<StationNode> stations) {
        this.stations = stations;
        for (int i = 0; i < stations.size(); i++) {
            StationNode station = stations.get(i);
            stationsByCell.computeIfAbsent(cell(cellOf(station.getLongitude()), cellOf(station.getLatitude())),
                    key -> new ArrayList<>()).add(i);
        }
    }

    /** Where a line passes a station: after point `segment`, `share` of the way to the next. */
    private record Passing(int station, int segment, double share, double meters) {
        double position() {
            return segment + share;
        }
    }

    static List<Stretch> of(List<StationNode> stations, List<ConnectionEdge> connections, TrackLines trackLines) {
        PrototypeTrackTraffic traffic = new PrototypeTrackTraffic(stations);
        Map<Long, Stretch> stretches = new HashMap<>();
        List<Optional<float[][]>> lines = connections.parallelStream()
                .map(edge -> trackLines.lineBetween(stations.get(edge.getFrom()).getLatitude(),
                        stations.get(edge.getFrom()).getLongitude(), stations.get(edge.getTo()).getLatitude(),
                        stations.get(edge.getTo()).getLongitude()))
                .toList();
        for (int i = 0; i < lines.size(); i++) {
            ConnectionEdge edge = connections.get(i);
            if (lines.get(i).isPresent()) {
                traffic.cut(edge, lines.get(i).get(), stretches);
            } else {
                add(stretches, edge.getFrom(), edge.getTo(), edge.getTrainsPerDay(), false, List.of(
                        traffic.pointOf(edge.getFrom()), traffic.pointOf(edge.getTo())));
            }
        }
        return List.copyOf(stretches.values());
    }

    private float[] pointOf(int station) {
        return new float[] {stations.get(station).getLongitude().floatValue(),
                stations.get(station).getLatitude().floatValue()};
    }

    private void cut(ConnectionEdge edge, float[][] line, Map<Long, Stretch> stretches) {
        Map<Integer, Passing> passed = new HashMap<>();
        for (int segment = 0; segment + 1 < line.length; segment++) collectPassed(line, segment, passed);
        passed.remove(edge.getFrom());
        passed.remove(edge.getTo());
        List<Passing> stops = new ArrayList<>();
        stops.add(new Passing(edge.getFrom(), 0, 0, 0));
        passed.values().stream().sorted((a, b) -> Double.compare(a.position(), b.position())).forEach(stops::add);
        stops.add(new Passing(edge.getTo(), line.length - 2, 1, 0));
        for (int i = 0; i + 1 < stops.size(); i++) {
            Passing from = stops.get(i);
            Passing to = stops.get(i + 1);
            List<float[]> points = new ArrayList<>();
            points.add(at(line, from));
            IntStream.rangeClosed(from.segment + 1, to.segment).forEach(point -> points.add(line[point]));
            points.add(at(line, to));
            add(stretches, from.station, to.station, edge.getTrainsPerDay(), true, points);
        }
    }

    private void collectPassed(float[][] line, int segment, Map<Integer, Passing> passed) {
        float[] a = line[segment];
        float[] b = line[segment + 1];
        for (int x = cellOf(Math.min(a[0], b[0])) - 1; x <= cellOf(Math.max(a[0], b[0])) + 1; x++) {
            for (int y = cellOf(Math.min(a[1], b[1])) - 1; y <= cellOf(Math.max(a[1], b[1])) + 1; y++) {
                for (int station : stationsByCell.getOrDefault(cell(x, y), List.of())) {
                    Passing passing = passing(station, a, b, segment);
                    if (passing.meters > PASSING_METERS) continue;
                    passed.merge(station, passing, (old, now) -> now.meters < old.meters ? now : old);
                }
            }
        }
    }

    private Passing passing(int station, float[] a, float[] b, int segment) {
        double lat = stations.get(station).getLatitude();
        double lon = stations.get(station).getLongitude();
        double lonMeters = METERS_PER_DEG * Math.cos(Math.toRadians(lat));
        double ax = (a[0] - lon) * lonMeters, ay = (a[1] - lat) * METERS_PER_DEG;
        double dx = (b[0] - a[0]) * lonMeters, dy = (b[1] - a[1]) * METERS_PER_DEG;
        double lengthSquared = dx * dx + dy * dy;
        double share = lengthSquared == 0 ? 0 : Math.clamp(-(ax * dx + ay * dy) / lengthSquared, 0, 1);
        return new Passing(station, segment, share, Math.hypot(ax + share * dx, ay + share * dy));
    }

    private static float[] at(float[][] line, Passing passing) {
        float[] a = line[passing.segment];
        float[] b = line[passing.segment + 1];
        return new float[] {(float) (a[0] + (b[0] - a[0]) * passing.share),
                (float) (a[1] + (b[1] - a[1]) * passing.share)};
    }

    private static void add(Map<Long, Stretch> stretches, int from, int to, double trainsPerDay, boolean onTrack,
                            List<float[]> points) {
        long key = (long) Math.min(from, to) << Integer.SIZE | Math.max(from, to);
        Stretch stretch = stretches.computeIfAbsent(key, k -> new Stretch(0, onTrack, thinned(points)));
        stretch.setTrainsPerDay(stretch.getTrainsPerDay() + trainsPerDay);
    }

    private static List<float[]> thinned(List<float[]> points) {
        List<float[]> kept = new ArrayList<>(List.of(points.getFirst()));
        for (float[] point : points.subList(1, points.size() - 1)) {
            float[] last = kept.getLast();
            if (Math.hypot(point[0] - last[0], point[1] - last[1]) > POINT_DISTANCE_DEG) kept.add(point);
        }
        kept.add(points.getLast());
        return kept;
    }

    private static int cellOf(double degrees) {
        return (int) Math.floor(degrees / CELL_DEG);
    }

    private static long cell(int x, int y) {
        return (long) x << Integer.SIZE | y & 0xffff_ffffL;
    }
}

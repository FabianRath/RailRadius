package com.railradius.service;

import com.railradius.dto.AdminLandscape.TrackStretch;
import com.railradius.model.Station;
import com.railradius.service.DailyTrains.StationPair;
import com.railradius.util.Coordinates;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Trains per day on each stretch of track (#349). Every connection is routed along the tracks ({@link TrackLines}) and
 * cut at each station it passes, so an express adds to the line it runs on instead of getting one of its own.
 */
final class TrackTraffic {

    // Grid the stations are looked up in; a cell is wider than PASSING_METERS up to 74° N
    private static final double CELL_DEG = 0.01;
    private static final double PASSING_METERS = 300;
    // Finer than the landscape's grid of about 1 km; keeps the answer for Europe to a few MB
    private static final double POINT_DISTANCE_DEG = 0.003;

    private final List<Station> stations;
    private final Map<Cell, List<Integer>> stationsByCell = new HashMap<>();
    private final Map<StationPair, TrackStretch> stretches = new HashMap<>();

    private record Cell(int x, int y) {}

    /** Where a line comes closest to a station: after point {@code segment}, {@code share} of the way to the next. */
    private record Passing(int station, int segment, double share, double meters) {

        double position() {
            return segment + share;
        }
    }

    private TrackTraffic(List<Station> stations) {
        this.stations = stations;
        for (int i = 0; i < stations.size(); i++) {
            Station station = stations.get(i);
            Cell cell = new Cell(cellOf(station.getLongitude()), cellOf(station.getLatitude()));
            stationsByCell.computeIfAbsent(cell, key -> new ArrayList<>()).add(i);
        }
    }

    /**
     * @param stations all with coordinates
     * @param trainsPerDay by pair of positions in stations
     */
    static List<TrackStretch> of(List<Station> stations, Map<StationPair, Double> trainsPerDay, TrackLines trackLines) {
        // Sorted, as the first line over a stretch gives it its shape: the same data has the same answer
        List<StationPair> pairs = trainsPerDay.keySet().stream()
                .sorted(Comparator.comparingInt(StationPair::first).thenComparingInt(StationPair::second)).toList();
        List<Optional<float[][]>> lines = pairs.parallelStream()
                .map(pair -> trackLines.lineBetween(stations.get(pair.first()), stations.get(pair.second())))
                .toList();
        TrackTraffic traffic = new TrackTraffic(stations);
        for (int i = 0; i < pairs.size(); i++) {
            traffic.add(pairs.get(i), lines.get(i), trainsPerDay.get(pairs.get(i)));
        }
        return List.copyOf(traffic.stretches.values());
    }

    private void add(StationPair pair, Optional<float[][]> line, double trainsPerDay) {
        if (line.isEmpty()) {
            float[][] straight = {pointOf(pair.first()), pointOf(pair.second())};
            addStretch(pair, trainsPerDay, false, straight);
            return;
        }
        float[][] points = line.get();
        List<Passing> stops = stopsAlong(pair, points);
        for (int i = 0; i + 1 < stops.size(); i++) {
            Passing from = stops.get(i);
            Passing to = stops.get(i + 1);
            addStretch(StationPair.of(from.station, to.station), trainsPerDay, true, between(points, from, to));
        }
    }

    private void addStretch(StationPair pair, double trainsPerDay, boolean onTrack, float[][] points) {
        TrackStretch stretch = stretches.computeIfAbsent(pair, key -> new TrackStretch(0, onTrack, points));
        stretch.setTrainsPerDay(stretch.getTrainsPerDay() + trainsPerDay);
    }

    /** The pair's first station, the stations the line passes in its order, and the pair's second station. */
    private List<Passing> stopsAlong(StationPair pair, float[][] line) {
        Map<Integer, Passing> passed = new HashMap<>();
        for (int segment = 0; segment + 1 < line.length; segment++) collectPassed(line, segment, passed);
        passed.remove(pair.first());
        passed.remove(pair.second());
        List<Passing> stops = new ArrayList<>();
        stops.add(new Passing(pair.first(), 0, 0, 0));
        passed.values().stream()
                .sorted(Comparator.comparingDouble(Passing::position).thenComparingInt(Passing::station))
                .forEach(stops::add);
        stops.add(new Passing(pair.second(), line.length - 2, 1, 0));
        return stops;
    }

    /** Adds the stations within reach of one segment, each where the whole line is closest to it. */
    private void collectPassed(float[][] line, int segment, Map<Integer, Passing> passed) {
        float[] a = line[segment];
        float[] b = line[segment + 1];
        for (int x = cellOf(Math.min(a[0], b[0])) - 1; x <= cellOf(Math.max(a[0], b[0])) + 1; x++) {
            for (int y = cellOf(Math.min(a[1], b[1])) - 1; y <= cellOf(Math.max(a[1], b[1])) + 1; y++) {
                for (int station : stationsByCell.getOrDefault(new Cell(x, y), List.of())) {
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
        double metersPerDegLat = Coordinates.METERS_PER_DEGREE_LATITUDE;
        double metersPerDegLon = metersPerDegLat * Math.cos(Math.toRadians(lat));
        double ax = (a[0] - lon) * metersPerDegLon;
        double ay = (a[1] - lat) * metersPerDegLat;
        double bx = (b[0] - lon) * metersPerDegLon;
        double by = (b[1] - lat) * metersPerDegLat;
        double share = Coordinates.shareAlongSegment(0, 0, ax, ay, bx, by);
        return new Passing(station, segment, share, Math.hypot(ax + share * (bx - ax), ay + share * (by - ay)));
    }

    /** The line from one passing to the next, without points closer together than the landscape shows. */
    private static float[][] between(float[][] line, Passing from, Passing to) {
        List<float[]> kept = new ArrayList<>();
        kept.add(at(line, from));
        for (int point = from.segment + 1; point <= to.segment; point++) {
            float[] last = kept.getLast();
            if (Math.hypot(line[point][0] - last[0], line[point][1] - last[1]) > POINT_DISTANCE_DEG) {
                kept.add(line[point]);
            }
        }
        kept.add(at(line, to));
        return kept.toArray(float[][]::new);
    }

    private static float[] at(float[][] line, Passing passing) {
        float[] a = line[passing.segment];
        float[] b = line[passing.segment + 1];
        return new float[] {(float) (a[0] + (b[0] - a[0]) * passing.share),
                (float) (a[1] + (b[1] - a[1]) * passing.share)};
    }

    private float[] pointOf(int station) {
        return new float[] {stations.get(station).getLongitude().floatValue(),
                stations.get(station).getLatitude().floatValue()};
    }

    private static int cellOf(double degrees) {
        return (int) Math.floor(degrees / CELL_DEG);
    }
}

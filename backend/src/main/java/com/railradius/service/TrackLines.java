package com.railradius.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.railradius.dto.JourneyLeg;
import com.railradius.dto.ReachableStation;
import com.railradius.model.Station;
import com.railradius.util.Coordinates;
import com.railradius.util.Step;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * The lines along the tracks that a journey's trains ride (#110): for each TRAIN leg one line per pair of consecutive
 * stops, routed on the {@link TrackNetwork} that scripts/rail-tracks.sh builds. Without that file journeys keep
 * their legs as they are, and the map draws straight lines.
 */
@Service
@Slf4j
public class TrackLines {

    // About 5 m: finer than the map shows a journey, and it keeps a long line to a few hundred points
    private static final double SIMPLIFY_TOLERANCE_DEG = 0.00005;
    // 5 decimals, about 1 m
    private static final double COORDINATE_SCALE = 1e5;
    // Most stations of a matching network lie on its track; far fewer means it was built for another area
    private static final double MIN_STATION_COVERAGE = 0.5;
    private static final double PERCENT = 100;

    // Read beside the store, so a start waits for the longer of the two only. Gives null without a network
    private final Step<TrackNetwork> loading;
    // Each line as lon, lat in turn: an array of two floats per point would take three times the heap
    private final Cache<StopPair, Optional<float[]>> lines;

    @Autowired
    public TrackLines(@Value("${railradius.tracks.file:data/rail-tracks.bin}") String file,
                      @Value("${railradius.tracks.cache-size:20000}") int cacheSize) {
        this(Step.start("track-network", () -> load(Path.of(file))), cacheSize);
    }

    TrackLines(TrackNetwork network, int cacheSize) {
        this(Step.of(network), cacheSize);
    }

    private TrackLines(Step<TrackNetwork> loading, int cacheSize) {
        this.loading = loading;
        this.lines = Caffeine.newBuilder().maximumSize(cacheSize).build();
    }

    /**
     * Logs which share of the stations has track in snapping reach, with a WARN when it is under half: the network
     * was then built for another area than the served feeds (the dev area on full data), and most journeys are
     * drawn as straight lines.
     */
    public void checkCoverage(Collection<Station> stations) {
        if (loading.join() == null) return;
        double coverage = coverage(stations);
        if (coverage < MIN_STATION_COVERAGE) {
            log.warn("Track network reaches only {} of the stations: built for another area than the feeds? "
                    + "Most journeys are drawn as straight lines; rebuild it with scripts/rail-tracks.sh",
                    String.format("%.0f %%", coverage * PERCENT));
        } else {
            log.info("Track network reaches {} of the stations", String.format("%.0f %%", coverage * PERCENT));
        }
    }

    /** The share of the stations with coordinates that have track within snapping reach; 1 for none. */
    double coverage(Collection<Station> stations) {
        TrackNetwork network = loading.join();
        List<Station> located = stations.stream().filter(Station::hasCoordinates).toList();
        long reached = located.parallelStream().filter(station -> reaches(network, station)).count();
        return located.isEmpty() ? 1 : (double) reached / located.size();
    }

    private static boolean reaches(TrackNetwork network, Station station) {
        double lat = station.getLatitude(), lon = station.getLongitude();
        return network.hasPointNear(lat, lon, TrackRoutes.SNAP_RADIUS_METERS)
                || !network.passingsBetweenPoints(lat, lon, TrackRoutes.SNAP_RADIUS_METERS).isEmpty();
    }

    private record StopPair(double fromLat, double fromLon, double toLat, double toLon) {
    }

    /**
     * Sets each TRAIN leg's track: one [lon, lat] line per stop pair from the leg's first stop to its last, null for
     * a pair the tracks don't join or a stop without coordinates. Leaves the legs as they are without a network.
     */
    public ReachableStation addTo(ReachableStation station, Function<String, Station> stations) {
        if (loading.join() == null) return station;
        List<String> path = station.getPath();
        // A train can pass a station twice, so each leg is looked up after the previous one, as the map does
        int searchFrom = 0;
        for (JourneyLeg leg : station.getLegs()) {
            if (!JourneyLegBuilder.LEG_TRAIN.equals(leg.getType())) continue;
            int from = indexOf(path, leg.getFromStopId(), searchFrom);
            int to = indexOf(path, leg.getToStopId(), from + 1);
            if (from < 0 || to < 0) continue;
            List<float[][]> track = new ArrayList<>();
            for (int i = from; i < to; i++) {
                track.add(line(stations.apply(path.get(i)), stations.apply(path.get(i + 1))));
            }
            leg.setTrack(track);
            searchFrom = to;
        }
        return station;
    }

    private static int indexOf(List<String> path, String stopId, int fromIndex) {
        if (fromIndex < 0) return -1;
        int index = path.subList(fromIndex, path.size()).indexOf(stopId);
        return index < 0 ? -1 : fromIndex + index;
    }

    private float[][] line(Station from, Station to) {
        if (!hasCoordinates(from) || !hasCoordinates(to)) return null;
        return lines.get(pairOf(from, to), pair -> route(pair).map(TrackLines::packed))
                .map(TrackLines::unpacked).orElse(null);
    }

    private static float[] packed(float[][] line) {
        float[] packed = new float[2 * line.length];
        for (int i = 0; i < line.length; i++) {
            packed[2 * i] = line[i][0];
            packed[2 * i + 1] = line[i][1];
        }
        return packed;
    }

    private static float[][] unpacked(float[] packed) {
        float[][] line = new float[packed.length / 2][];
        for (int i = 0; i < line.length; i++) {
            line[i] = new float[] {packed[2 * i], packed[2 * i + 1]};
        }
        return line;
    }

    /**
     * The line between two stations with coordinates; empty if the tracks don't join them. Not cached: the landscape
     * (#349) asks for every connection once, which would push the journeys' lines out.
     */
    Optional<float[][]> lineBetween(Station from, Station to) {
        return loading.join() == null ? Optional.empty() : route(pairOf(from, to));
    }

    private static StopPair pairOf(Station from, Station to) {
        return new StopPair(from.getLatitude(), from.getLongitude(), to.getLatitude(), to.getLongitude());
    }

    private static boolean hasCoordinates(Station station) {
        return station != null && station.hasCoordinates();
    }

    /** From the station along the track to the other station, simplified. */
    private Optional<float[][]> route(StopPair pair) {
        TrackNetwork network = loading.join();
        return TrackRoutes.route(network, pair.fromLat, pair.fromLon, pair.toLat, pair.toLon).map(trackPoints -> {
            double[] lons = new double[trackPoints.length + 2];
            double[] lats = new double[trackPoints.length + 2];
            lons[0] = pair.fromLon;
            lats[0] = pair.fromLat;
            for (int i = 0; i < trackPoints.length; i++) {
                lons[i + 1] = network.lon(trackPoints[i]);
                lats[i + 1] = network.lat(trackPoints[i]);
            }
            lons[lons.length - 1] = pair.toLon;
            lats[lats.length - 1] = pair.toLat;
            boolean[] keep = simplified(lons, lats);
            List<float[]> points = new ArrayList<>();
            for (int i = 0; i < keep.length; i++) {
                if (keep[i]) points.add(new float[] {rounded(lons[i]), rounded(lats[i])});
            }
            return points.toArray(float[][]::new);
        });
    }

    private static float rounded(double degrees) {
        return (float) (Math.round(degrees * COORDINATE_SCALE) / COORDINATE_SCALE);
    }

    /** Douglas–Peucker: the points to keep so that no dropped one lies farther than the tolerance from the line. */
    private static boolean[] simplified(double[] xs, double[] ys) {
        boolean[] keep = new boolean[xs.length];
        keep[0] = true;
        keep[xs.length - 1] = true;
        Deque<int[]> spans = new ArrayDeque<>();
        spans.push(new int[] {0, xs.length - 1});
        while (!spans.isEmpty()) {
            int[] span = spans.pop();
            int farthest = -1;
            double farthestDeg = SIMPLIFY_TOLERANCE_DEG;
            for (int i = span[0] + 1; i < span[1]; i++) {
                double deg = Coordinates.distanceToSegment(xs[i], ys[i],
                        xs[span[0]], ys[span[0]], xs[span[1]], ys[span[1]]);
                if (deg > farthestDeg) {
                    farthestDeg = deg;
                    farthest = i;
                }
            }
            if (farthest < 0) continue;
            keep[farthest] = true;
            spans.push(new int[] {span[0], farthest});
            spans.push(new int[] {farthest, span[1]});
        }
        return keep;
    }

    private static TrackNetwork load(Path file) {
        if (!Files.exists(file)) {
            log.info("No track network at {}: journeys are drawn as straight lines", file);
            return null;
        }
        try {
            long startMs = System.currentTimeMillis();
            TrackNetwork network = TrackNetwork.read(file);
            log.info("Track network: {} points, {} junctions, {} chains in {} ms", network.pointCount(),
                    network.junctionCount(), network.chainCount(), System.currentTimeMillis() - startMs);
            return network;
        } catch (IOException | RuntimeException e) {
            log.error("Could not read the track network {}: journeys are drawn as straight lines", file, e);
            return null;
        }
    }
}

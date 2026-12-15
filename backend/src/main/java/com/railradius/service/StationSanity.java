package com.railradius.service;

import com.railradius.dto.AppliedStationOverride;
import com.railradius.dto.FlaggedStation;
import com.railradius.dto.StationSanityReport;
import com.railradius.model.Connection;
import com.railradius.model.Station;
import com.railradius.util.Coordinates;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Finds stops whose feed data is clearly wrong (#115), once all feeds are loaded and before the stations are merged;
 * the report names the station each flagged stop was merged into as well.
 * The rules only flag stops; they never change data, as no rule knows the right position. A flagged stop is fixed by
 * a line in {@code station-overrides.txt} ({@link StationOverrides}), which the loader has already applied. Rules:
 * <ul>
 *   <li>{@code speed}: most of the stop's edges imply a speed no train runs, between stops far apart;</li>
 *   <li>{@code range}: the coordinates are out of range, or lie in a covered country only when swapped;</li>
 *   <li>{@code country}: the stop lies more than 5 km outside every covered country, far out at sea or far off.
 *       Closer is left alone: the simplified coastlines put some coastal stations in the sea.</li>
 * </ul>
 * Stops a person checked and found right, or merged into another station ({@code checked}, {@code merge} in
 * {@code station-overrides.txt}), are not flagged.
 * The report of the last load from the zips is kept in a file next to the binary cache, so a start from the cache
 * still shows it in the admin panel.
 */
@Component
@Slf4j
public class StationSanity {

    // Faster than any scheduled train (the fastest run ~350 km/h)
    private static final double MAX_SPEED_KMH = 400;
    // Shorter edges are left alone: a few minutes off in the times or a zero-minute hop make any short edge "fast"
    private static final double MIN_SPEED_CHECK_DISTANCE_METERS = 20_000;
    private static final double METERS_PER_KM = 1000;
    private static final double SECONDS_PER_HOUR = 3600;
    private static final double MAX_LATITUDE_DEG = 90;
    private static final double MAX_LONGITUDE_DEG = 180;
    private static final String STORE_SUFFIX = ".bin";
    private static final String REPORT_SUFFIX = "-sanity.json";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final CountryLocator countryLocator;
    private final Path reportFile;
    private volatile StationSanityReport report;

    StationSanity(CountryLocator countryLocator,
                  @Value("${railradius.gtfs.store-file:data/gtfs-store.bin}") String storeFile) {
        this.countryLocator = countryLocator;
        Path store = Path.of(storeFile).toAbsolutePath();
        String name = store.getFileName().toString();
        String base = name.endsWith(STORE_SUFFIX) ? name.substring(0, name.length() - STORE_SUFFIX.length()) : name;
        this.reportFile = store.resolveSibling(base + REPORT_SUFFIX);
    }

    /** Edge between two stops, with the median scheduled run time of the trains on it. */
    private record Edge(Station from, Station to, double distanceMeters, double speedKmh) {}

    /** Flags the network's stops, as their feeds have them: call before the station merge. */
    List<FlaggedStation> flag(RailNetwork network) {
        Set<String> checkedIds = network.appliedOverrides().stream()
                .filter(applied -> applied.getAction().equals("checked") || applied.getAction().equals("merge"))
                .map(AppliedStationOverride::getStopId)
                .collect(Collectors.toSet());
        List<FlaggedStation> flagged = new ArrayList<>(speedFlags(network));
        flagged.addAll(positionFlags(network));
        flagged.removeIf(flag -> checkedIds.contains(flag.getStopId()));
        flagged.sort(Comparator.comparing(FlaggedStation::getRule).thenComparing(FlaggedStation::getStopId));
        return flagged;
    }

    /**
     * Adds to each flag the station its stop ended up in, logs and stores the report with the overrides the loader
     * applied: call after the station merge, with the flags {@link #flag} gave before it.
     */
    void publish(RailNetwork network, List<FlaggedStation> flagged) {
        for (FlaggedStation flag : flagged) {
            Station station = network.getStation(network.stationOf(flag.getStopId()));
            if (station == null) continue;
            flag.setStationId(station.getId());
            flag.setStationName(station.getName());
        }
        StationSanityReport checked = StationSanityReport.builder()
                .loadedAt(Instant.now().toString())
                .overrides(network.appliedOverrides())
                .unusedOverrides(network.unusedOverrides())
                .flagged(flagged)
                .removed(network.removedStations())
                .build();
        logSummary(checked);
        report = checked;
        save(checked);
    }

    /** The last load's report; an empty one if no load from the zips has written one. */
    public StationSanityReport report() {
        StationSanityReport current = report;
        if (current == null) {
            current = load().orElseGet(() -> StationSanityReport.builder()
                    .overrides(List.of()).unusedOverrides(List.of()).flagged(List.of()).removed(List.of()).build());
            report = current;
        }
        return current;
    }

    private List<FlaggedStation> speedFlags(RailNetwork network) {
        Map<String, Integer> edgeCounts = new HashMap<>();
        Map<String, List<Edge>> fastEdges = new HashMap<>();
        for (Station from : network.stations()) {
            for (String toId : network.getNeighbors(from.getId())) {
                Station to = network.getStation(toId);
                if (to == null) continue;
                edgeCounts.merge(from.getId(), 1, Integer::sum);
                edgeCounts.merge(toId, 1, Integer::sum);
                edge(from, to, network.getConnections(from.getId(), toId)).ifPresent(edge -> {
                    fastEdges.computeIfAbsent(from.getId(), k -> new ArrayList<>()).add(edge);
                    fastEdges.computeIfAbsent(toId, k -> new ArrayList<>()).add(edge);
                });
            }
        }
        List<FlaggedStation> flagged = new ArrayList<>();
        fastEdges.forEach((stopId, edges) -> {
            long blamed = edges.stream().filter(edge -> blames(edge, stopId, fastEdges, edgeCounts)).count();
            if (blamed * 2 <= edgeCounts.get(stopId)) return;
            Edge fastest = edges.stream().max(Comparator.comparingDouble(Edge::speedKmh)).orElseThrow();
            Station station = network.getStation(stopId);
            Station other = fastest.from() == station ? fastest.to() : fastest.from();
            flagged.add(flag(station, "speed", String.format("%d of %d edges too fast, e.g. %.0f km/h over %.0f km to %s",
                    blamed, edgeCounts.get(stopId), fastest.speedKmh(), fastest.distanceMeters() / METERS_PER_KM,
                    other.getId())));
        });
        return flagged;
    }

    /** The edge if its trains would run faster than any train; empty for short edges and plausible speeds. */
    private static Optional<Edge> edge(Station from, Station to, List<Connection> connections) {
        if (connections.isEmpty()) return Optional.empty();
        double distanceMeters = Coordinates.distanceMeters(from.getLatitude(), from.getLongitude(),
                to.getLatitude(), to.getLongitude());
        if (distanceMeters < MIN_SPEED_CHECK_DISTANCE_METERS) return Optional.empty();
        int[] durations = connections.stream()
                .mapToInt(c -> c.getArrivalTimeSeconds() - c.getDepartureTimeSeconds())
                .sorted()
                .toArray();
        int medianSeconds = durations[durations.length / 2];
        if (medianSeconds < 0) return Optional.empty();
        double speedKmh = speedKmh(distanceMeters, medianSeconds);
        return speedKmh > MAX_SPEED_KMH ? Optional.of(new Edge(from, to, distanceMeters, speedKmh)) : Optional.empty();
    }

    /**
     * Whether a train covering the distance in that time runs faster than any train, by the same limits as the
     * {@code speed} rule; the loader drops a trip with such a hop (#244: placeholder times of one minute per stop).
     */
    static boolean fasterThanAnyTrain(double distanceMeters, int seconds) {
        return distanceMeters >= MIN_SPEED_CHECK_DISTANCE_METERS && seconds >= 0
                && speedKmh(distanceMeters, seconds) > MAX_SPEED_KMH;
    }

    private static double speedKmh(double distanceMeters, int seconds) {
        return seconds == 0 ? Double.POSITIVE_INFINITY : distanceMeters / METERS_PER_KM / (seconds / SECONDS_PER_HOUR);
    }

    /**
     * A fast edge is the fault of the end that has more fast edges, by share and then by number: the wrong stop
     * makes every edge it has fast, its neighbours only the one to it. Both ends are blamed when that is a tie.
     */
    private static boolean blames(Edge edge, String stopId, Map<String, List<Edge>> fastEdges,
                                  Map<String, Integer> edgeCounts) {
        String otherId = edge.from().getId().equals(stopId) ? edge.to().getId() : edge.from().getId();
        Comparator<String> byFastShare = Comparator
                .comparingDouble((String id) -> (double) fastEdges.get(id).size() / edgeCounts.get(id))
                .thenComparingInt(id -> fastEdges.get(id).size());
        return byFastShare.compare(stopId, otherId) >= 0;
    }

    private List<FlaggedStation> positionFlags(RailNetwork network) {
        List<FlaggedStation> flagged = new ArrayList<>();
        for (Station station : network.stations()) {
            double lat = station.getLatitude();
            double lon = station.getLongitude();
            if (Math.abs(lat) > MAX_LATITUDE_DEG || Math.abs(lon) > MAX_LONGITUDE_DEG) {
                flagged.add(flag(station, "range", "coordinates out of range"));
            } else if (countryLocator.countryAt(lat, lon).isEmpty()) {
                Optional<String> swapped = Math.abs(lon) <= MAX_LATITUDE_DEG
                        ? countryLocator.countryAt(lon, lat) : Optional.empty();
                flagged.add(swapped
                        .map(iso -> flag(station, "range", "in " + iso + " only with lat and lon swapped"))
                        .orElseGet(() -> flag(station, "country", "more than 5 km outside every covered country")));
            }
        }
        return flagged;
    }

    private static FlaggedStation flag(Station station, String rule, String evidence) {
        return FlaggedStation.builder()
                .stopId(station.getId())
                .name(station.getName())
                .latitude(station.getLatitude())
                .longitude(station.getLongitude())
                .rule(rule)
                .evidence(evidence)
                .build();
    }

    private static void logSummary(StationSanityReport checked) {
        Map<String, Long> byRule = new HashMap<>();
        checked.getFlagged().forEach(f -> byRule.merge(f.getRule(), 1L, Long::sum));
        Map<String, Long> byAction = new HashMap<>();
        checked.getOverrides().forEach(o -> byAction.merge(o.getAction(), 1L, Long::sum));
        log.info("Station sanity: overrides {} ({} unused), flagged {} (see the admin panel)",
                byAction, checked.getUnusedOverrides().size(), byRule);
        checked.getFlagged().forEach(f -> log.debug("  {} {} ({}): {}", f.getRule(), f.getStopId(), f.getName(),
                f.getEvidence()));
    }

    private void save(StationSanityReport checked) {
        try {
            Files.createDirectories(reportFile.getParent());
            JSON.writeValue(reportFile.toFile(), checked);
        } catch (IOException | JacksonException e) {
            log.warn("Station sanity report not written to {}", reportFile, e);
        }
    }

    private Optional<StationSanityReport> load() {
        if (!Files.exists(reportFile)) return Optional.empty();
        try {
            return Optional.of(JSON.readValue(reportFile.toFile(), StationSanityReport.class));
        } catch (JacksonException e) {
            log.warn("Station sanity report {} not readable", reportFile, e);
            return Optional.empty();
        }
    }
}

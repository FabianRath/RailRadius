package com.railradius.service;

import com.railradius.model.Station;
import lombok.extern.slf4j.Slf4j;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * What the network reach rides (#297): the store's trips, and after them the rail lines without timetable. A line is
 * numbered like a trip from the store's trip count on, its stops like events from the store's event count on, and the
 * stations only such lines serve from the store's station count on, so a search and its result name a ride the same
 * way whichever it is. The store itself never holds them, so the modes with times can't ride them.
 */
@Slf4j
final class LineNetwork {

    /** A line without timetable as one direction rides it: its stations by index in this network, in order. */
    record UntimedLine(String name, TripInfo info, int[] stations) {
    }

    private final TimetableStore store;
    private final List<Station> addedStations;
    private final Map<String, Integer> addedIndexes = new HashMap<>();
    private final List<UntimedLine> lines;
    // Per line its first stop, counted over all lines, and one past the last line's end
    private final int[] lineStart;
    private final int[] stopStation;
    private final Map<Integer, Integer> stoppingLines = new HashMap<>();
    // Built by the first network search; kept here, so it goes with its store
    private StopPatterns stopPatterns;

    /** The store's trips only. */
    static LineNetwork timetabled(TimetableStore store) {
        return new LineNetwork(store, List.of(), List.of());
    }

    /** @param addedStations the stations the store lacks; the first gets the index after the store's last */
    LineNetwork(TimetableStore store, List<Station> addedStations, List<UntimedLine> lines) {
        this.store = store;
        this.addedStations = List.copyOf(addedStations);
        this.lines = List.copyOf(lines);
        for (Station station : addedStations) {
            addedIndexes.put(station.getId(), store.stations().size() + addedIndexes.size());
        }
        lineStart = new int[lines.size() + 1];
        for (int line = 0; line < lines.size(); line++) {
            lineStart[line + 1] = lineStart[line] + lines.get(line).stations().length;
        }
        stopStation = lines.stream().flatMapToInt(line -> Arrays.stream(line.stations())).toArray();
        for (UntimedLine line : lines) {
            Arrays.stream(line.stations()).distinct().forEach(s -> stoppingLines.merge(s, 1, Integer::sum));
        }
    }

    TimetableStore store() {
        return store;
    }

    /** Built on the first call, with that call's day ({@link StopPatterns#of}). */
    synchronized StopPatterns stopPatterns(int todayEpochDay) {
        if (stopPatterns == null) {
            long startMs = System.currentTimeMillis();
            stopPatterns = StopPatterns.of(this, todayEpochDay);
            log.info("Network reach lines built in {} ms: {} stop patterns, {}",
                    System.currentTimeMillis() - startMs, stopPatterns.patternCount(),
                    String.format("%.1f MB", stopPatterns.sizeBytes() / 1e6));
        }
        return stopPatterns;
    }

    /** The stations only lines without timetable serve. */
    List<Station> addedStations() {
        return addedStations;
    }

    Optional<Station> addedStation(String stationId) {
        return Optional.ofNullable(addedIndexes.get(stationId))
                .map(index -> addedStations.get(index - store.stations().size()));
    }

    int stationCount() {
        return store.stations().size() + addedStations.size();
    }

    String stationId(int station) {
        int added = station - store.stations().size();
        return added < 0 ? store.stations().id(station) : addedStations.get(added).getId();
    }

    OptionalInt stationIndex(String stationId) {
        Integer added = addedIndexes.get(stationId);
        return added == null ? store.stations().indexOf(stationId) : OptionalInt.of(added);
    }

    /** The store's trips and the lines without timetable. */
    int tripCount() {
        return store.tripCount() + lines.size();
    }

    boolean isUntimed(int trip) {
        return trip >= store.tripCount();
    }

    int firstEvent(int trip) {
        return isUntimed(trip) ? store.eventCount() + lineStart[trip - store.tripCount()] : store.firstEvent(trip);
    }

    /** One past the trip's last event. */
    int endEvent(int trip) {
        return isUntimed(trip) ? store.eventCount() + lineStart[trip - store.tripCount() + 1] : store.endEvent(trip);
    }

    int tripOf(int event) {
        int stop = event - store.eventCount();
        if (stop < 0) return store.tripOf(event);
        // Every line has stops, so its start is found once; an insertion point is one past the stop's line
        int found = Arrays.binarySearch(lineStart, stop);
        return store.tripCount() + (found >= 0 ? found : -found - 2);
    }

    int station(int event) {
        int stop = event - store.eventCount();
        return stop < 0 ? store.station(event) : stopStation[stop];
    }

    /** Whether the trip rides on from the event, not its last, to its next one; a line without timetable always does. */
    boolean hasLeg(int event) {
        return event >= store.eventCount() || store.hasLeg(event);
    }

    /** Whether passengers may board at the event; always on a line without timetable. */
    boolean mayBoard(int event) {
        return event >= store.eventCount() || store.access().mayBoard(event);
    }

    /** Whether passengers may leave at the event; always on a line without timetable. */
    boolean mayAlight(int event) {
        return event >= store.eventCount() || store.access().mayAlight(event);
    }

    boolean isEstimated(int trip) {
        return !isUntimed(trip) && store.isEstimated(trip);
    }

    /** Of a trip with a timetable: whether it is theoretical ({@link NetworkMode}). */
    boolean isTheoretical(int trip) {
        return DataQuality.isTheoretical(store.qualityBits(trip));
    }

    /** Of a trip with a timetable: on how many days from todayEpochDay on it runs; the most for every day. */
    int dayCount(int trip, int todayEpochDay) {
        ServiceDays days = store.dayPatterns().days(store.dayPattern(trip));
        return days == ServiceDays.EVERY_DAY ? Integer.MAX_VALUE : days.dayCountFrom(todayEpochDay);
    }

    Optional<String> routeName(int trip) {
        return isUntimed(trip) ? Optional.ofNullable(untimed(trip).name()) : store.routeName(trip);
    }

    /** The train number (always null), headsign and operator of a line without timetable. */
    TripInfo untimedInfo(int trip) {
        return untimed(trip).info();
    }

    /** How many trips the mode rides stop at the station, in the network reach with the lines without timetable. */
    int stoppingTripCount(int station, NetworkMode mode) {
        int trips = station < store.stations().size() ? store.stoppingTripCount(station, mode) : 0;
        return mode.hasTimes() ? trips : trips + stoppingLines.getOrDefault(station, 0);
    }

    private UntimedLine untimed(int trip) {
        return lines.get(trip - store.tripCount());
    }
}

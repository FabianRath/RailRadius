package com.railradius.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.BiConsumer;
import java.util.function.IntPredicate;
import java.util.function.Predicate;

/**
 * What a search found (S19): per station its path with the fewest transfers ({@link NativeReachabilitySearch#search}).
 * It holds the labels of the chosen paths and of the rides before them, copied out of the engine, and per
 * station the label of its path's last ride. A path's transfers and duration are at hand; its stations,
 * rides and running days are built from the {@link TimetableStore} when it is asked for ({@link #journey}), so
 * a stored result is a few arrays. A result with fewer transfers is a view on the same arrays. It keeps the
 * {@link ServedGraph} it was searched on, so it is described by that graph even after a load replaced it (#19).
 */
final class CompactResult {

    /** The label before a first ride, and that of the start's empty path. */
    static final int NO_LABEL = -1;

    private static final PathSummary START_PATH = new PathSummary(0, 0, false, false, Frequency.NONE);

    /**
     * A path's transfers and duration, whether one of its trains has estimated days ({@link DataQuality}, #259), and
     * whether it rides a line without timetable, as only a network reach path can (#297), and how often there is one
     * like it (#421): all the stream sends of it.
     */
    record PathSummary(int transfers, int durationMinutes, boolean estimated, boolean untimed, Frequency frequency) {}

    /** A path from startId: its rides with their days, and its duration. */
    record Journey(String startId, RideList rideList, int durationMinutes) {}

    /**
     * A ride as positions in the {@link LineNetwork}, for a timetabled train the store's: its trip and the events it is
     * boarded and left at.
     */
    record Ride(int trip, int boardEvent, int alightEvent) {}

    /**
     * A path's rides in order, the exact days on which the whole journey runs, and each ride's days: a journey
     * without trip IDs, which a browser's store lacks (#10), and what a browser sends to have the server build the
     * journey (#11).
     */
    record RideList(List<Ride> rides, ServiceDays runningDays, List<JourneyRunningDays.RideDays> rideDays) {}

    /** The columns of the search's labels that journeys need, as arrays of exact size. */
    record Labels(int[] trip, int[] previous, int[] durationMinutes, short[] boardIdx, short[] alightIdx,
                  byte[] transfers) {

        long sizeBytes() {
            return (long) trip.length * (3 * Integer.BYTES + 2 * Short.BYTES + Byte.BYTES);
        }
    }

    private final ServedGraph served;
    private final LineNetwork lines;
    // Only for its clock: which days are past
    private final TransitGraph graph;
    private final int searchedOnEpochDay;
    // The days a journey shows: those the search compared, of the trips its mode rides
    private final SearchHorizon horizon;
    private final NetworkMode mode;
    private final String startId;
    private final Labels labels;
    // Per station in the LineNetwork, or the store only for a timed search: its path's last label, or NO_LABEL
    private final int[] labelOfStation;
    // Per station Frequency.ofPacked's number; empty for the network reach
    private final int[] frequencyOfStation;
    private final int maxTransfers;

    CompactResult(ServedGraph served, TransitGraph graph, int searchedOnEpochDay, SearchHorizon horizon,
                  NetworkMode mode, String startId, Labels labels, int[] labelOfStation, int[] frequencyOfStation,
                  int maxTransfers) {
        this.served = served;
        this.lines = served.lines();
        this.graph = graph;
        this.searchedOnEpochDay = searchedOnEpochDay;
        this.horizon = horizon;
        this.mode = mode;
        this.startId = startId;
        this.labels = labels;
        this.labelOfStation = labelOfStation;
        this.frequencyOfStation = frequencyOfStation;
        this.maxTransfers = maxTransfers;
    }

    /** Calls the action with every station that has a path and the path; the start station has its empty path. */
    void forEachStation(BiConsumer<String, PathSummary> action) {
        forEachStation(stationId -> true, action);
    }

    /** {@link #forEachStation}, building the paths of the wanted stations only. */
    void forEachStation(Predicate<String> wanted, BiConsumer<String, PathSummary> action) {
        if (wanted.test(startId)) action.accept(startId, START_PATH);
        for (int station = 0; station < labelOfStation.length; station++) {
            if (!hasPathWithin(station)) continue;
            String stationId = lines.stationId(station);
            if (wanted.test(stationId)) action.accept(stationId, summary(station));
        }
    }

    /** The station's path; empty if it has none. */
    Optional<PathSummary> path(String stationId) {
        if (stationId.equals(startId)) return Optional.of(START_PATH);
        return stationWithin(stationId).stream().mapToObj(this::summary).findFirst();
    }

    /**
     * The station's path, as {@link #path} names it.
     *
     * @throws IllegalArgumentException if the station has none
     */
    Journey journey(String stationId) {
        int last = label(stationId);
        int durationMinutes = last == NO_LABEL ? 0 : labels.durationMinutes()[last];
        return new Journey(startId, rideList(stationId), durationMinutes);
    }

    /**
     * The rides of the station's path.
     *
     * @throws IllegalArgumentException if the station has none
     */
    RideList rideList(String stationId) {
        return rideList(lines.store(), rides(stationId), graph, horizon, mode);
    }

    /**
     * The rides of the station's path without their days: a network reach journey's lines (#281).
     *
     * @throws IllegalArgumentException if the station has none
     */
    List<Ride> rides(String stationId) {
        List<Ride> rides = new ArrayList<>();
        for (int label = label(stationId); label != NO_LABEL; label = labels.previous()[label]) {
            int firstEvent = lines.firstEvent(labels.trip()[label]);
            rides.add(new Ride(labels.trip()[label], firstEvent + labels.boardIdx()[label],
                    firstEvent + labels.alightIdx()[label]));
        }
        return rides.reversed();
    }

    /**
     * The paths with at most this many transfers: the stations a search with that many finds, each with the same
     * transfers. Now and then such a search shows another of several equally good trains.
     */
    CompactResult withMaxTransfers(int transfers) {
        return new CompactResult(served, graph, searchedOnEpochDay, horizon, mode, startId, labels, labelOfStation,
                frequencyOfStation, Math.min(transfers, maxTransfers));
    }

    String startId() {
        return startId;
    }

    /** The graph the result was searched on. */
    ServedGraph served() {
        return served;
    }

    /** The day that was today when the search started: it rides only trains that run from then on. */
    int searchedOnEpochDay() {
        return searchedOnEpochDay;
    }

    /** Stations with a path, the start station included. */
    int stationCount() {
        int count = 1;
        for (int station = 0; station < labelOfStation.length; station++) {
            if (hasPathWithin(station)) count++;
        }
        return count;
    }

    /** Bytes of the arrays; a view shares them with the result it was cut from. */
    long sizeBytes() {
        return labels.sizeBytes() + (long) (labelOfStation.length + frequencyOfStation.length) * Integer.BYTES;
    }

    /** The path of a station that has one. */
    private PathSummary summary(int station) {
        int label = labelOfStation[station];
        Frequency frequency =
                mode.hasTimes() ? Frequency.ofPacked(frequencyOfStation[station]) : Frequency.NONE;
        return new PathSummary(labels.transfers()[label], labels.durationMinutes()[label],
                ridesTrip(label, lines::isEstimated), ridesTrip(label, lines::isUntimed), frequency);
    }

    // Worked out from the rides when asked, so a label needs no column for it
    private boolean ridesTrip(int label, IntPredicate kind) {
        for (int ride = label; ride != NO_LABEL; ride = labels.previous()[ride]) {
            if (kind.test(labels.trip()[ride])) return true;
        }
        return false;
    }

    private boolean hasPathWithin(int station) {
        int label = labelOfStation[station];
        return label != NO_LABEL && labels.transfers()[label] <= maxTransfers;
    }

    /** The label of the station's path's last ride, or {@link #NO_LABEL} for the start's empty path. */
    private int label(String stationId) {
        if (stationId.equals(startId)) return NO_LABEL;
        return labelOfStation[stationWithin(stationId)
                .orElseThrow(() -> new IllegalArgumentException("No path to " + stationId))];
    }

    /** The station's index, empty if it has no path. */
    private OptionalInt stationWithin(String stationId) {
        OptionalInt station = lines.stationIndex(stationId);
        // A timed search's result has no entries for the stations only lines without timetable serve
        if (station.isEmpty() || station.getAsInt() >= labelOfStation.length || !hasPathWithin(station.getAsInt())) {
            return OptionalInt.empty();
        }
        return station;
    }

    /**
     * The rides with the exact days within the horizon on which all of them run and their own; graph only tells which
     * days are past.
     */
    static RideList rideList(TimetableStore store, List<Ride> rides, TransitGraph graph, SearchHorizon horizon,
                             NetworkMode mode) {
        JourneyRunningDays.SoFar days = JourneyRunningDays.SoFar.START;
        List<JourneyRunningDays.RideDays> rideDays = new ArrayList<>();
        for (Ride ride : rides) {
            JourneyRunningDays.Added added = JourneyRunningDays.withRide(days, store, ride.boardEvent(),
                    ride.alightEvent(), graph, horizon, mode);
            rideDays.add(added.ride());
            days = added.soFar();
        }
        return new RideList(rides, days.days(), rideDays);
    }

    /**
     * The stations the rides pass, each stop once: the journey's path. It begins where the first ride is boarded, in a
     * search from a city (#423) at one of its stations; without a ride it is the start alone.
     */
    static List<String> stationIds(LineNetwork lines, String startId, List<Ride> rides) {
        List<String> stationIds = new ArrayList<>();
        stationIds.add(rides.isEmpty() ? startId : lines.stationId(lines.station(rides.getFirst().boardEvent())));
        for (Ride ride : rides) {
            for (int event = ride.boardEvent(); event < ride.alightEvent(); event++) {
                stationIds.add(lines.stationId(lines.station(event + 1)));
            }
        }
        return stationIds;
    }
}

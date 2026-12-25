package com.railradius.service;

import com.railradius.model.Connection;
import com.railradius.model.JourneyPath;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import java.util.function.BiConsumer;
import java.util.function.IntPredicate;

/**
 * What a search found (S19): per station its paths by ascending transfers ({@link NativeReachabilitySearch#search}).
 * It holds the labels of the chosen paths and of the rides before them, copied out of the engine, and per
 * station its chosen labels by ascending transfers. A path's transfers and duration are at hand; its stations,
 * connections and running days are built from the {@link TimetableStore} when it is asked for ({@link #journey}), so
 * a stored result is a few arrays. A result with fewer transfers is a view on the same arrays. It keeps the
 * {@link ServedGraph} it was searched on, so it is described by that graph even after a load replaced it (#19).
 */
final class CompactResult {

    /** The label before a first ride, and that of the start's empty path. */
    static final int NO_LABEL = -1;

    private static final List<PathSummary> START_PATHS = List.of(new PathSummary(0, 0, false, false));

    /**
     * A path's transfers and duration, whether one of its trains has estimated days ({@link DataQuality}, #259), and
     * whether it rides a line without timetable, as only a network reach path can (#297): all the stream sends of it.
     */
    record PathSummary(int transfers, int durationMinutes, boolean estimated, boolean untimed) {}

    /** A path's stations and connections, the exact days on which the whole journey runs, and each ride's days. */
    record Journey(JourneyPath path, ServiceDays runningDays, List<JourneyRunningDays.RideDays> rideDays) {}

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
    // The days a journey shows: those the search compared
    private final SearchHorizon horizon;
    private final String startId;
    private final Labels labels;
    private final ChosenPaths.ByStation chosen;
    private final int maxTransfers;

    CompactResult(ServedGraph served, TransitGraph graph, int searchedOnEpochDay, SearchHorizon horizon,
                  String startId, Labels labels, ChosenPaths.ByStation chosen, int maxTransfers) {
        this.served = served;
        this.lines = served.lines();
        this.graph = graph;
        this.searchedOnEpochDay = searchedOnEpochDay;
        this.horizon = horizon;
        this.startId = startId;
        this.labels = labels;
        this.chosen = chosen;
        this.maxTransfers = maxTransfers;
    }

    /** Calls the action with every station that has a path and its paths; the start station has its one empty path. */
    void forEachStation(BiConsumer<String, List<PathSummary>> action) {
        action.accept(startId, START_PATHS);
        for (int station = 0; station + 1 < chosen.start().length; station++) {
            if (hasPathWithin(station)) action.accept(lines.stationId(station), paths(station));
        }
    }

    /** The station's paths by ascending transfers; empty if it has none. */
    List<PathSummary> paths(String stationId) {
        if (stationId.equals(startId)) return START_PATHS;
        OptionalInt station = chosenIndex(stationId);
        return station.isPresent() ? paths(station.getAsInt()) : List.of();
    }

    /**
     * The station's path with this many transfers, one of {@link #paths}.
     *
     * @throws IllegalArgumentException if the station has no such path
     */
    Journey journey(String stationId, int transfers) {
        return journey(label(stationId, transfers));
    }

    /**
     * The rides of the station's path with this many transfers, one of {@link #paths}.
     *
     * @throws IllegalArgumentException if the station has no such path
     */
    RideList rideList(String stationId, int transfers) {
        return rideList(label(stationId, transfers));
    }

    /**
     * The rides of the station's path with this many transfers, one of {@link #paths}, without their days: a network
     * reach journey's lines (#281).
     *
     * @throws IllegalArgumentException if the station has no such path
     */
    List<Ride> rides(String stationId, int transfers) {
        return rides(label(stationId, transfers));
    }

    /**
     * The paths with at most this many transfers: the stations a search with that many finds, each with the same
     * transfers. Now and then such a search shows another of several equally good trains.
     */
    CompactResult withMaxTransfers(int transfers) {
        return new CompactResult(served, graph, searchedOnEpochDay, horizon, startId, labels, chosen,
                Math.min(transfers, maxTransfers));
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
        for (int station = 0; station + 1 < chosen.start().length; station++) {
            if (hasPathWithin(station)) count++;
        }
        return count;
    }

    /** Bytes of the arrays; a view shares them with the result it was cut from. */
    long sizeBytes() {
        return labels.sizeBytes() + chosen.sizeBytes();
    }

    private List<PathSummary> paths(int station) {
        List<PathSummary> paths = new ArrayList<>();
        for (int i = chosen.start()[station]; i < chosen.start()[station + 1]; i++) {
            int label = chosen.labels()[i];
            if (labels.transfers()[label] > maxTransfers) break;
            paths.add(new PathSummary(labels.transfers()[label], labels.durationMinutes()[label],
                    ridesTrip(label, lines::isEstimated), ridesTrip(label, lines::isUntimed)));
        }
        return paths;
    }

    // Worked out from the rides when asked, so a label needs no column for it
    private boolean ridesTrip(int label, IntPredicate kind) {
        for (int ride = label; ride != NO_LABEL; ride = labels.previous()[ride]) {
            if (kind.test(labels.trip()[ride])) return true;
        }
        return false;
    }

    // A timed search's result has no entries for the stations only lines without timetable serve
    private OptionalInt chosenIndex(String stationId) {
        OptionalInt station = lines.stationIndex(stationId);
        return station.isPresent() && station.getAsInt() + 1 < chosen.start().length ? station : OptionalInt.empty();
    }

    // A station's first path has its fewest transfers
    private boolean hasPathWithin(int station) {
        int first = chosen.start()[station];
        return first < chosen.start()[station + 1] && labels.transfers()[chosen.labels()[first]] <= maxTransfers;
    }

    /** The label of the station's path's last ride, or {@link #NO_LABEL} for the start's empty path. */
    private int label(String stationId, int transfers) {
        if (stationId.equals(startId) && transfers == 0) return NO_LABEL;
        OptionalInt station = chosenIndex(stationId);
        if (station.isPresent()) {
            for (int i = chosen.start()[station.getAsInt()]; i < chosen.start()[station.getAsInt() + 1]; i++) {
                int label = chosen.labels()[i];
                if (labels.transfers()[label] == transfers && transfers <= maxTransfers) return label;
            }
        }
        throw new IllegalArgumentException("No path with " + transfers + " transfers to " + stationId);
    }

    /** The rides up to and including the one of label with their days; none for {@link #NO_LABEL}. */
    private RideList rideList(int last) {
        return rideList(lines.store(), rides(last), graph, horizon);
    }

    /** The rides up to and including the one of label; none for {@link #NO_LABEL}. */
    private List<Ride> rides(int last) {
        List<Integer> backwards = new ArrayList<>();
        for (int label = last; label != NO_LABEL; label = labels.previous()[label]) {
            backwards.add(label);
        }
        List<Ride> rides = new ArrayList<>();
        for (int label : backwards.reversed()) {
            int firstEvent = lines.firstEvent(labels.trip()[label]);
            rides.add(new Ride(labels.trip()[label], firstEvent + labels.boardIdx()[label],
                    firstEvent + labels.alightIdx()[label]));
        }
        return rides;
    }

    /** The journey ending with the ride of label, or the start's empty one for {@link #NO_LABEL}. */
    private Journey journey(int last) {
        boolean start = last == NO_LABEL;
        return journey(lines, startId, rideList(last), start ? 0 : labels.durationMinutes()[last]);
    }

    /**
     * The rides with the exact days within the horizon on which all of them run and their own; graph only tells which
     * days are past.
     */
    static RideList rideList(TimetableStore store, List<Ride> rides, TransitGraph graph, SearchHorizon horizon) {
        JourneyRunningDays.SoFar days = JourneyRunningDays.SoFar.START;
        List<JourneyRunningDays.RideDays> rideDays = new ArrayList<>();
        for (Ride ride : rides) {
            JourneyRunningDays.SoFar after =
                    JourneyRunningDays.withRide(days, store, ride.boardEvent(), ride.alightEvent(), graph, horizon);
            rideDays.add(JourneyRunningDays.rideDays(days, after, store, ride.boardEvent(), ride.alightEvent(), graph,
                    horizon));
            days = after;
        }
        return new RideList(rides, days.days(), rideDays);
    }

    /** The journey of the rides from startId, which the first ride boards at; one transfer between two rides. */
    static Journey journey(LineNetwork lines, String startId, RideList rideList, int durationMinutes) {
        List<Connection> connections = new ArrayList<>();
        for (Ride ride : rideList.rides()) {
            for (int event = ride.boardEvent(); event < ride.alightEvent(); event++) {
                connections.add(lines.store().legConnection(event));
            }
        }
        JourneyPath path = JourneyPath.builder()
                .stationIds(stationIds(lines, startId, rideList.rides()))
                .connections(connections)
                .transfers(Math.max(0, rideList.rides().size() - 1))
                .totalDurationMinutes(durationMinutes)
                .build();
        return new Journey(path, rideList.runningDays(), rideList.rideDays());
    }

    /** The stations the rides pass from startId on, each stop once: the journey's path. */
    static List<String> stationIds(LineNetwork lines, String startId, List<Ride> rides) {
        List<String> stationIds = new ArrayList<>(List.of(startId));
        for (Ride ride : rides) {
            for (int event = ride.boardEvent(); event < ride.alightEvent(); event++) {
                stationIds.add(lines.stationId(lines.station(event + 1)));
            }
        }
        return stationIds;
    }
}

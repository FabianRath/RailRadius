package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.Coordinates;
import com.railradius.util.GtfsTime;

import java.util.Arrays;
import java.util.function.IntFunction;

/**
 * The stop times of one trip while {@link FeedTripBuilder} works on it: the first {@link #count} entries of the
 * arrays. One instance holds one trip after the other.
 */
final class TripStopTimes {

    private static final int MAX_TOO_FAST_HOPS = 2;
    // Two stops this near are less than 19 km apart, too short a hop to be too fast (TrainSpeed)
    private static final double SHORT_HOP_DEG = 0.12;

    /**
     * A raw stop as the feed's trips need it; station is null for one without a place. A coach rule drops the trips
     * that call there, a cut rule cuts them, and at the end of a cut edge the next stop decides.
     */
    record Stop(String rawId, Station station, int number, boolean hidden, int clockErrorSeconds,
                NotRailRules.Rule coachRule, NotRailRules.Rule cutRule, boolean endsCutEdge) {}

    int count;
    Stop[] stop = new Stop[0];
    private int[] sequences = new int[0];
    int[] arrivals = new int[0];
    int[] departures = new int[0];
    byte[] access = new byte[0];

    /** Takes the trip's stop times in hand, without those at hidden stops, in the order of the file. */
    void take(RailStopTimes rows, int firstRun, IntFunction<Stop> stopOfNumber) {
        count = 0;
        for (int run = firstRun; run != RailStopTimes.NO_RUN; run = rows.nextRun(run)) {
            int rowCount = rows.runEnd(run) - rows.runStart(run);
            if (stop.length < count + rowCount) growTo(2 * (count + rowCount));
            for (int row = rows.runStart(run); row < rows.runEnd(run); row++) {
                Stop at = stopOfNumber.apply(rows.stop(row));
                if (at.hidden()) continue;
                stop[count] = at;
                sequences[count] = rows.sequence(row);
                arrivals[count] = onRightClock(rows.arrivalSeconds(row), at);
                departures[count] = onRightClock(rows.departureSeconds(row), at);
                access[count++] = rows.access(row);
            }
        }
    }

    private static int onRightClock(int seconds, Stop at) {
        return seconds == UntimedStops.NO_TIME ? seconds : seconds + at.clockErrorSeconds();
    }

    private void growTo(int capacity) {
        stop = Arrays.copyOf(stop, capacity);
        sequences = Arrays.copyOf(sequences, capacity);
        arrivals = Arrays.copyOf(arrivals, capacity);
        departures = Arrays.copyOf(departures, capacity);
        access = Arrays.copyOf(access, capacity);
    }

    /** By insertion, as nearly every trip is in order; stops with one sequence number stay in the order of the file. */
    void sortBySequence() {
        for (int i = 1; i < count; i++) {
            int sequence = sequences[i];
            if (sequences[i - 1] <= sequence) continue;
            Stop moved = stop[i];
            int arrival = arrivals[i];
            int departure = departures[i];
            byte stopAccess = access[i];
            int to = i;
            for (; to > 0 && sequences[to - 1] > sequence; to--) {
                stop[to] = stop[to - 1];
                sequences[to] = sequences[to - 1];
                arrivals[to] = arrivals[to - 1];
                departures[to] = departures[to - 1];
                access[to] = access[to - 1];
            }
            stop[to] = moved;
            sequences[to] = sequence;
            arrivals[to] = arrival;
            departures[to] = departure;
            access[to] = stopAccess;
        }
    }

    /** Fills blank times ({@link UntimedStops}) and leaves out the stops that stay without one. */
    void fillUntimedStops() {
        boolean allTimed = true;
        for (int i = 0; i < count; i++) {
            allTimed &= arrivals[i] != UntimedStops.NO_TIME && departures[i] != UntimedStops.NO_TIME;
        }
        if (allTimed) return;
        int[] filledArrivals = Arrays.copyOf(arrivals, count);
        int[] filledDepartures = Arrays.copyOf(departures, count);
        double[] gapMeters = new double[count];
        Station placed = null;
        for (int i = 0; i < count; i++) {
            Station here = stop[i].station();
            if (here != null) {
                if (i > 0) gapMeters[i] = placed == null ? Double.NaN : placed.metersTo(here);
                placed = here;
            } else if (arrivals[i] != UntimedStops.NO_TIME || departures[i] != UntimedStops.NO_TIME) {
                // No distance to or from a timed stop without a place: that stretch is shared out by count
                gapMeters[i] = Double.NaN;
                placed = null;
            }
        }
        UntimedStops.fill(filledArrivals, filledDepartures, gapMeters);
        int kept = 0;
        for (int i = 0; i < count; i++) {
            if (filledArrivals[i] == UntimedStops.NO_TIME) continue;
            stop[kept] = stop[i];
            access[kept] = access[i];
            arrivals[kept] = filledArrivals[i];
            departures[kept++] = filledDepartures[i];
        }
        count = kept;
    }

    /**
     * China's feed gives the arrival of some trains that stand at a station over midnight a day too late (47:50, then
     * a departure at 24:09), which would make every journey past that stop a day longer. An arrival after its own
     * departure loses a day if it then lies between the departure of the stop before and its own.
     */
    void takeDayOffLateArrivals() {
        for (int i = 1; i < count; i++) {
            int dayEarlier = arrivals[i] - GtfsTime.SECONDS_PER_DAY;
            if (arrivals[i] > departures[i] && dayEarlier <= departures[i] && dayEarlier >= departures[i - 1]) {
                arrivals[i] = dayEarlier;
            }
        }
    }

    /**
     * Amtrak's feed gives a stop on a wrong clock, an hour early, and as the train then arrives there before it has left
     * the stop before, that stop and all after it a day late. No train runs a whole day between two stops: a hop that
     * long loses a day, unless the train would then be faster than any.
     */
    void takeDayOffLateStops() {
        int lateSeconds = 0;
        for (int i = 1; i < count; i++) {
            int hopSeconds = arrivals[i] - lateSeconds - GtfsTime.SECONDS_PER_DAY - departures[i - 1];
            if (hopSeconds >= 0 && !isTooFast(stop[i - 1].station(), stop[i].station(), hopSeconds)) {
                lateSeconds += GtfsTime.SECONDS_PER_DAY;
            }
            arrivals[i] -= lateSeconds;
            departures[i] -= lateSeconds;
        }
    }

    private static boolean isTooFast(Station from, Station to, int seconds) {
        return from != null && to != null && TrainSpeed.fasterThanAnyTrain(from.metersTo(to), seconds);
    }

    boolean hasPlaceholderTimes() {
        int tooFastHops = 0;
        for (int i = 1; i < count; i++) {
            Station from = stop[i - 1].station();
            Station to = stop[i].station();
            if (from == null || to == null || Coordinates.areNear(from.getLatitude(), from.getLongitude(),
                    to.getLatitude(), to.getLongitude(), SHORT_HOP_DEG)) {
                continue;
            }
            if (TrainSpeed.fasterThanAnyTrain(from.metersTo(to), arrivals[i] - departures[i - 1])
                    && ++tooFastHops > MAX_TOO_FAST_HOPS) {
                return true;
            }
        }
        return false;
    }
}

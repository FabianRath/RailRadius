package com.railradius.service;

/**
 * Times for the stops a trip passes without them (#244: Georgia's feed leaves the halts between its timed stations
 * blank, which GTFS allows and leaves to consumers to interpolate).
 */
final class UntimedStops {

    /** A blank arrival or departure time. */
    static final int NO_TIME = -1;

    private UntimedStops() {}

    /**
     * Fills the blank times of one trip's stops in place: a stop with one time blank takes the other, a stop with both
     * blank a time between the timed stops around it, shared out by the distance along the stops between them (by
     * stop count where those have no distance). Stops before the first or after the last timed stop stay blank.
     *
     * @param gapMeters distance from the stop before to each stop, its first entry unused
     */
    static void fill(int[] arrivals, int[] departures, double[] gapMeters) {
        for (int i = 0; i < arrivals.length; i++) {
            if (arrivals[i] == NO_TIME) arrivals[i] = departures[i];
            if (departures[i] == NO_TIME) departures[i] = arrivals[i];
        }
        int lastTimed = -1;
        for (int i = 0; i < arrivals.length; i++) {
            if (arrivals[i] == NO_TIME) continue;
            if (lastTimed >= 0 && i - lastTimed > 1) fillBetween(lastTimed, i, arrivals, departures, gapMeters);
            lastTimed = i;
        }
    }

    private static void fillBetween(int from, int to, int[] arrivals, int[] departures, double[] gapMeters) {
        double totalMeters = 0;
        for (int i = from + 1; i <= to; i++) totalMeters += gapMeters[i];
        int runSeconds = arrivals[to] - departures[from];
        double meters = 0;
        for (int i = from + 1; i < to; i++) {
            meters += gapMeters[i];
            double share = totalMeters > 0 ? meters / totalMeters : (double) (i - from) / (to - from);
            arrivals[i] = departures[from] + (int) Math.round(share * runSeconds);
            departures[i] = arrivals[i];
        }
    }
}

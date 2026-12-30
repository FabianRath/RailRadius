package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.service.MergedTrips.Trip;
import lombok.RequiredArgsConstructor;

import java.util.HashSet;
import java.util.Set;

/**
 * Whether a train that runs on as another trip ({@link ThroughTrainLinks}) goes on, by the stations of the two trips:
 * not back the way it came, and not round to near where it began.
 */
@RequiredArgsConstructor
final class WayForward {

    // Of its way over the cut, how far a train at least gets from its start: one that turns round is another train. By
    // number a real one gets as little as 0.39 (Praha-Kladno-Kralupy), Melbourne's trains that turn round up to 0.42
    static final double MIN_BY_NUMBER = 0.35;
    static final double MIN_IN_SEAT = 0.45;
    // Of the shorter part's stations, how many the other part may pass too: a train may reverse and pass a few again
    private static final double MAX_SHARED_STATIONS = 1.0 / 3;

    private final RailNetwork network;

    /** Whether the second trip mostly passes the stations of the first again. */
    static boolean goesBack(Trip first, Trip second) {
        Set<Integer> before = new HashSet<>();
        for (int i = 0; i < first.stopCount() - 1; i++) before.add(first.station(i));
        Set<Integer> after = new HashSet<>();
        for (int i = 1; i < second.stopCount(); i++) after.add(second.station(i));
        long shared = after.stream().filter(before::contains).count();
        return shared > MAX_SHARED_STATIONS * Math.min(before.size(), after.size());
    }

    /** Whether the second trip brings the train back near where the first began, by whatever line. */
    boolean turnsRound(Trip first, Trip second, double minWayForward) {
        return isNearStart(first, second, second.lastStation(), minWayForward);
    }

    /**
     * How many of the second trip's stops, from its first, the train goes on with where it is known to go on: all of
     * them, unless it calls at a station again, or, where the whole trip would bring it back near its start, up to the
     * last stop that still takes it further from there.
     */
    int stopsLeadingOn(Trip first, Trip second) {
        Set<Integer> called = new HashSet<>();
        for (int stop = 0; stop < first.stopCount(); stop++) called.add(first.station(stop));
        boolean comesBack = turnsRound(first, second, MIN_IN_SEAT);
        int leading = 1;
        while (leading < second.stopCount() && called.add(second.station(leading))
                && !(comesBack && isNearStart(first, second, second.station(leading), MIN_IN_SEAT))) {
            leading++;
        }
        return leading;
    }

    /** Whether the train, at this station of the second trip, is back near where the first began. */
    private boolean isNearStart(Trip first, Trip second, int station, double minWayForward) {
        Station start = network.station(first.station(0));
        Station cut = network.station(second.station(0));
        Station there = network.station(station);
        return start.metersTo(there) < minWayForward * (start.metersTo(cut) + cut.metersTo(there));
    }
}

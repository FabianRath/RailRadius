package com.railradius.service;

import com.railradius.model.Station;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Gives the legs of a trip that runs one edge twice the same times, those of one of them. Trips were once looked up
 * by edge, where the last leg listed at an edge stood for all of the trip there, and the store keeps to that. The legs
 * of a trip were listed in their order; merging stations put the legs of a merged stop's edges behind those of the
 * edge they became one with, stop by stop, and at each stop edge by edge in the order of a hash map.
 */
final class RepeatedLegs {

    private static final String EDGE_SEPARATOR = "->";
    private static final int NOT_MERGED = -1;

    private final StationEdges edges;
    private final List<Station> stations;
    // The edges' places in the map; worked out only if a trip needs it, which few do
    private int[] edgePlace;

    /** edges: all that the feeds' trips run, in the order they were first used, by the stations' own numbers. */
    RepeatedLegs(StationEdges edges, List<Station> stations) {
        this.edges = edges;
        this.stations = stations;
    }

    /**
     * Settles the trips as the merge that is about to move their stations to the canonical ones does.
     *
     * @param aliases   the stations to be merged into another one, in the order that is done
     * @param canonical by station the one it will be then, itself if it stays
     */
    void settle(List<TripColumns> trips, int[] aliases, int[] canonical) {
        int[] mergeStep = new int[canonical.length];
        Arrays.fill(mergeStep, NOT_MERGED);
        for (int step = 0; step < aliases.length; step++) mergeStep[aliases[step]] = step;
        trips.parallelStream().forEach(columns -> {
            for (int trip = 0; trip < columns.tripCount(); trip++) {
                if (runsAnEdgeTwice(columns, trip, canonical)) settle(columns, trip, mergeStep, canonical);
            }
        });
    }

    private static boolean runsAnEdgeTwice(TripColumns columns, int trip, int[] canonical) {
        int lastLeg = columns.endStop(trip) - 1;
        for (int leg = columns.firstStop(trip); leg < lastLeg; leg++) {
            for (int later = leg + 1; later < lastLeg; later++) {
                if (isSameEdge(columns, leg, later, canonical)) return true;
            }
        }
        return false;
    }

    private static boolean isSameEdge(TripColumns columns, int leg, int other, int[] canonical) {
        return canonical[columns.station(leg)] == canonical[columns.station(other)]
                && canonical[columns.station(leg + 1)] == canonical[columns.station(other + 1)];
    }

    private void settle(TripColumns columns, int trip, int[] mergeStep, int[] canonical) {
        int first = columns.firstStop(trip);
        int legCount = columns.stopCount(trip) - 1;
        int[] standsFor = new int[legCount];
        for (int leg = 0; leg < legCount; leg++) {
            int last = first + leg;
            for (int other = first; other < first + legCount; other++) {
                if (isSameEdge(columns, last, other, canonical) && isListedLater(columns, other, last, mergeStep)) {
                    last = other;
                }
            }
            standsFor[leg] = last;
        }
        int[] departures = Arrays.stream(standsFor).map(columns::departureSeconds).toArray();
        int[] arrivals = Arrays.stream(standsFor).map(leg -> columns.arrivalSeconds(leg + 1)).toArray();
        for (int leg = 0; leg < legCount; leg++) columns.setLeg(first + leg, departures[leg], arrivals[leg]);
    }

    /** Of two legs whose edges become one, whether the first is listed there after the second. */
    private boolean isListedLater(TripColumns columns, int leg, int other, int[] mergeStep) {
        int step = mergeStep(columns, leg, mergeStep);
        int otherStep = mergeStep(columns, other, mergeStep);
        if (step != otherStep) return step > otherStep;
        int edge = edges.numberOf(columns.station(leg), columns.station(leg + 1));
        int otherEdge = edges.numberOf(columns.station(other), columns.station(other + 1));
        return edge == otherEdge ? leg > other : place(edge) > place(otherEdge);
    }

    /** When the leg's edge moves: at the first merge of one of its ends. */
    private static int mergeStep(TripColumns columns, int leg, int[] mergeStep) {
        int from = mergeStep[columns.station(leg)];
        int to = mergeStep[columns.station(leg + 1)];
        return from == NOT_MERGED ? to : to == NOT_MERGED ? from : Math.min(from, to);
    }

    private synchronized int place(int edge) {
        if (edgePlace == null) {
            Map<String, Integer> numbers = new ConcurrentHashMap<>();
            for (int number = 0; number < edges.size(); number++) {
                int added = number;
                numbers.computeIfAbsent(stations.get(edges.from(number)).getId() + EDGE_SEPARATOR
                        + stations.get(edges.to(number)).getId(), key -> added);
            }
            edgePlace = new int[edges.size()];
            int place = 0;
            for (int number : numbers.values()) edgePlace[number] = place++;
        }
        return edgePlace[edge];
    }
}

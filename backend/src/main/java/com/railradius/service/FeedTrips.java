package com.railradius.service;

import com.railradius.model.Station;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;

/**
 * The kept trips of a feed and what they use, on its own: nothing in it depends on another feed or on the network.
 *
 * @param stations the stations the trips stop at, in the order the trips first use them as read, before they are
 *                 sorted by ID; its place is a station's number in the columns and the edges
 * @param columns  the trips in ID order
 * @param edges    the edges the trips run, in the order they first use them as read
 * @param seatTransfers trip pairs a passenger stays seated between
 */
record FeedTrips(List<Station> stations, TripColumns columns, StationEdges edges,
                 List<SeatTransfers.Pair> seatTransfers) {

    static final FeedTrips NONE = new FeedTrips(List.of(), new TripColumns(), new StationEdges(),
            List.of());

    /**
     * The trips without those {@link WrongTimes} finds, with stations and edges numbered as those kept first use them.
     * {@code stations} are by their number in the columns; seatTransfers name trips without their parts.
     */
    static FeedTrips of(TripColumns columns, List<Station> stations, List<SeatTransfers.Pair> seatTransfers) {
        StationEdges edges = edges(columns, IntStream.range(0, columns.tripCount()).toArray());
        BitSet dropped = WrongTimes.trips(columns, stations, edges);
        int[] kept = IntStream.range(0, columns.tripCount()).filter(trip -> !dropped.get(trip)).toArray();
        // A trip can bring in a station that no kept trip uses, and stops without a trip have a number here too
        int[] newNumber = new int[stations.size()];
        Arrays.fill(newNumber, StationEdges.UNKNOWN);
        List<Station> used = new ArrayList<>();
        for (int trip : kept) {
            for (int stop = columns.firstStop(trip); stop < columns.endStop(trip); stop++) {
                int station = columns.station(stop);
                if (newNumber[station] != StationEdges.UNKNOWN) continue;
                newNumber[station] = used.size();
                used.add(stations.get(station));
            }
        }
        StationEdges keptEdges = new StationEdges();
        StationEdges oldEdges = dropped.isEmpty() ? edges : edges(columns, kept);
        for (int edge = 0; edge < oldEdges.size(); edge++) {
            keptEdges.add(newNumber[oldEdges.from(edge)], newNumber[oldEdges.to(edge)]);
        }
        String[] ids = new String[columns.tripCount()];
        for (int trip : kept) ids[trip] = columns.id(trip);
        return new FeedTrips(used, columns.packed(inIdOrder(kept, ids), newNumber), keptEdges,
                SeatTransfers.ofParts(seatTransfers, Arrays.stream(kept).mapToObj(trip -> ids[trip])));
    }

    int legCount() {
        return columns.stopCount() - columns.tripCount();
    }

    private static StationEdges edges(TripColumns columns, int[] trips) {
        StationEdges edges = new StationEdges();
        for (int trip : trips) {
            for (int stop = columns.firstStop(trip) + 1; stop < columns.endStop(trip); stop++) {
                edges.add(columns.station(stop - 1), columns.station(stop));
            }
        }
        return edges;
    }

    /** The trips by ID; of two with one ID, as where a feed gives a headway twice, the last one. */
    private static int[] inIdOrder(int[] trips, String[] ids) {
        int[] order = Arrays.stream(trips).boxed().sorted(Comparator.comparing(trip -> ids[trip]))
                .mapToInt(Integer::intValue).toArray();
        return IntStream.range(0, order.length)
                .filter(i -> i + 1 == order.length || !ids[order[i]].equals(ids[order[i + 1]]))
                .map(i -> order[i]).toArray();
    }
}

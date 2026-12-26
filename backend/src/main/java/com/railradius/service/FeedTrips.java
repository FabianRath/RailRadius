package com.railradius.service;

import com.railradius.model.Station;

import java.util.List;

/**
 * The kept trips of a feed and what they use, on its own: nothing in it depends on another feed or on the network.
 *
 * @param stations the stations the trips stop at, in the order the trips first use them; its place is a station's
 *                 number in the columns and the edges
 * @param columns  the trips in ID order
 * @param edges    the edges the trips run, in the order they first use them
 * @param seatTransfers trip pairs a passenger stays seated between
 */
record FeedTrips(List<Station> stations, TripColumns columns, StationEdges edges,
                 List<SeatTransfers.Pair> seatTransfers) {

    static final FeedTrips NONE = new FeedTrips(List.of(), new TripColumns(), new StationEdges(),
            List.of());

    int legCount() {
        return columns.stopCount() - columns.tripCount();
    }
}

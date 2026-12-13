package com.railradius.service;

import java.util.Arrays;

/**
 * Per round of a compact search: the journey minutes below which a boarding or an arrival can still lead to a
 * candidate of some station's result. A candidate must be faster than every ride with fewer transfers at its station
 * ({@link StationCandidatesFlat#accepts}), so a ride that reaches every later stop too slowly for that, and from which
 * no boarding within the transfers left can do better, adds nothing to the result. On the full data that is all but
 * about 1 % of a large search's rides in its last round.
 * <p>
 * The limits are upper bounds: a boarding at an event is useful only if its minutes are below the event's board limit,
 * an arrival only if they are below its station's feed limit. A limit counts the best later stop of the trip, a
 * change there onto the station's best departure without waiting, and so on; days are not looked at. A candidate
 * needs a ride that passes the limits all along, since journeys only grow longer along a trip and through a transfer,
 * and the stations' thresholds only fall from round to round. One level, a pass backwards over the trips of the
 * start's network, covers one boarding; a round needs one per boarding it allows from here on (MAX_LEVELS).
 * <p>
 * Leaving out a ride that fails them changes no candidate on its own, but the rides left can then pass stops that
 * the left-out ride's days would have cut them off at ({@link TripProgressFlat}), so a station can find a journey
 * it missed before, which the regular journey chooser may then prefer (decisions.md).
 */
final class ProductiveLimits {

    // Above every journey's minutes and far from overflowing when a trip's legs are taken off it
    private static final int UNLIMITED = Integer.MAX_VALUE / 2;
    private static final int NEVER = Integer.MIN_VALUE / 2;
    // More levels cost more passes than their pruning saves on the full data: a round before them gets no limits
    private static final int MAX_LEVELS = 2;
    // A level's passes pay off once the round boards from at least one arrival per this many trips of the start's
    // network: a small search skips them (decisions.md)
    private static final int TRIPS_PER_ARRIVAL = 4;

    // Board limits as chars: at most 0 (no boarding helps) up to UNLIMITED_CHAR (any may), which the minutes of a
    // journey stay below (PackedMinutes)
    private static final char UNLIMITED_CHAR = Character.MAX_VALUE;

    private final TimetableStore store;
    // Per event: the board limit there, clamped to chars; 0 where no ride leaves it
    private final char[] boardLimit;
    // Per station: the most minutes with which an arrival there boards something useful
    private final int[] feedLimit;
    // Per station: the most minutes with which an arrival there helps, a candidate there included
    private final int[] arrivalLimit;
    private final int[] threshold;
    // Per chunk of trips and station: the best board limit of the chunk's departures there
    private final int[][] chunkFeeds;
    private int startStation;
    private boolean active;
    private StoreNetworks.Network network;

    ProductiveLimits(TimetableStore store) {
        this.store = store;
        int stationCount = store.stations().size();
        this.boardLimit = new char[store.eventCount()];
        this.feedLimit = new int[stationCount];
        this.arrivalLimit = new int[stationCount];
        this.threshold = new int[stationCount];
        this.chunkFeeds = new int[Parallel.CHUNKS][stationCount];
    }

    /**
     * Works out the limits for a round whose boardings are followed by at most boardingsAfter more, with the
     * candidates' thresholds as they are now, from arrivals recorded by the round before. The start station never
     * gets a candidate, and nothing boards there. It sets no limits beyond {@link #MAX_LEVELS} or for a round too small
     * to pay for the passes. It looks only at the start's network, which no ride leaves.
     */
    void compute(int startStation, StoreNetworks.Network network, StationCandidatesFlat candidates,
                 int boardingsAfter, long arrivals) {
        active = boardingsAfter <= MAX_LEVELS
                && arrivals * TRIPS_PER_ARRIVAL >= (boardingsAfter + 1L) * network.tripCount();
        if (!active) return;
        this.startStation = startStation;
        this.network = network;
        int firstStation = network.firstStation();
        Parallel.range(network.endStation() - firstStation).forEach(i -> {
            int station = firstStation + i;
            int fastest = candidates.fastestBefore(station);
            threshold[station] = station == startStation ? NEVER : fastest == Integer.MAX_VALUE ? UNLIMITED : fastest;
            arrivalLimit[station] = threshold[station];
        });
        for (int level = 0; ; level++) {
            Parallel.range(Parallel.CHUNKS).forEach(this::computeChunk);
            Parallel.range(network.endStation() - firstStation).forEach(i -> computeFeed(firstStation + i));
            if (level == boardingsAfter) break;
        }
    }

    /** Whether the last {@link #compute} set limits. */
    boolean active() {
        return active;
    }

    /** Boarding at the event with this many minutes or more leads to no candidate. */
    int boardLimit(int event) {
        if (!active) return UNLIMITED;
        char limit = boardLimit[event];
        return limit == UNLIMITED_CHAR ? UNLIMITED : limit;
    }

    /** Arriving at the station with this many minutes or more boards nothing that leads to a candidate. */
    int feedLimit(int station) {
        return active ? feedLimit[station] : UNLIMITED;
    }

    long sizeBytes() {
        return (long) boardLimit.length * Character.BYTES
                + (3L * feedLimit.length + (long) Parallel.CHUNKS * feedLimit.length) * Integer.BYTES;
    }

    /**
     * Backwards over each of the chunk's trips of the start's network: leaving an event, the ride arrives at the next
     * stop after its leg, and goes on from there after its dwell if it may leave it, as {@link RoundRiding} rides.
     */
    private void computeChunk(int chunk) {
        int[] feeds = chunkFeeds[chunk];
        Arrays.fill(feeds, network.firstStation(), network.endStation(), NEVER);
        int from = network.firstTrip() + (int) ((long) network.tripCount() * chunk / Parallel.CHUNKS);
        int to = network.firstTrip() + (int) ((long) network.tripCount() * (chunk + 1) / Parallel.CHUNKS);
        for (int position = to - 1; position >= from; position--) {
            int trip = network.trips()[position];
            int through = NEVER;
            for (int event = store.endEvent(trip) - 1; event >= store.firstEvent(trip); event--) {
                int legMinutes = store.boardLegMinutes(event);
                if (legMinutes == TimetableStore.RIDE_ENDS) {
                    boardLimit[event] = 0;
                    through = NEVER;
                    continue;
                }
                int limit = Math.max(arrivalLimit[store.station(event + 1)], through);
                int board = limit - legMinutes;
                boardLimit[event] = (char) Math.max(0, Math.min(board, UNLIMITED_CHAR));
                through = limit - store.throughMinutes(event);
                int station = store.station(event);
                if (board > feeds[station]) feeds[station] = board;
            }
        }
    }

    /** The best board limit of the station's departures, over the chunks, and what an arrival there may take. */
    private void computeFeed(int station) {
        int limit = NEVER;
        for (int[] feeds : chunkFeeds) {
            limit = Math.max(limit, feeds[station]);
        }
        feedLimit[station] = station == startStation ? NEVER : limit;
        arrivalLimit[station] = Math.max(threshold[station], feedLimit[station]);
    }
}

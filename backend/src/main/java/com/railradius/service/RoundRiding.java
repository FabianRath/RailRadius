package com.railradius.service;

import java.util.Arrays;
import java.util.List;

/**
 * Rides one round's boardings of a compact search with the trips in parallel. Rides of one trip depend on each other
 * through its {@link TripProgressFlat} slots, so each trip's rides run in the order the round boarded them, on one
 * thread; rides of different trips share only the stations' candidates. Those, and the rows the next round boards
 * from, are added afterwards on one thread in boarding order, so the result is the same as riding the boardings one
 * after the other.
 * <p>
 * A ride offers only the stops that can still become candidates of its round: faster than every ride with fewer
 * transfers, and at most {@link StationCandidatesFlat#MAX_SLOWER_MINUTES} slower than the fastest offered there so
 * far by any thread. That fastest only falls, so the stations' candidates in boarding order see every stop they
 * would keep.
 */
final class RoundRiding {

    private static final int INITIAL_CAPACITY = 1 << 10;
    private static final int EVENT_SHIFT = Integer.SIZE;
    private static final long MINUTES_MASK = 0xFFFF_FFFFL;

    private final TimetableStore store;
    private final TripProgressFlat progress;
    private final LabelArena labels;
    // Per station: the candidates' threshold at the round's start, and the fastest stop offered in the round so far
    private final int[] fewerMinutes;
    private final int[] offeredMinutes;
    private final Chunk[] chunks = new Chunk[Parallel.CHUNKS];
    // Per boarding, in boarding order; a departure is its event << 1 | whether the wait passes midnight
    private int[] departures = new int[INITIAL_CAPACITY];
    private int[] trips = new int[INITIAL_CAPACITY];

    private int[] previous = new int[INITIAL_CAPACITY];
    private char[] boardMinutes = new char[INITIAL_CAPACITY];
    private char[] recordedStops = new char[INITIAL_CAPACITY];
    private int[] offerStart = new int[INITIAL_CAPACITY];
    private char[] offerCount = new char[INITIAL_CAPACITY];
    private int count;

    /**
     * One thread's share of the trips, by trip index modulo the chunks: its boardings in boarding order, the trips
     * they reach first in this search and where their slots go, and the stops its rides offer as event << 32 |
     * minutes.
     */
    private static final class Chunk {
        final IntList boardings = new IntList();
        final IntList newTrips = new IntList();
        int slotCount;
        int firstSlot;
        long[] offers = new long[INITIAL_CAPACITY];
        int offerCount;
        long stopArrivals;
    }

    /** What a round's rides need besides the boardings: all of it is read only while the trips are ridden. */
    record Round(int startStation, StoreNetworks.Network network, int transfers, int maxTransfers,
                 long[] patternDays) {}

    RoundRiding(TimetableStore store, TripProgressFlat progress, LabelArena labels) {
        this.store = store;
        this.progress = progress;
        this.labels = labels;
        this.fewerMinutes = new int[store.stations().size()];
        this.offeredMinutes = new int[store.stations().size()];
        for (int chunk = 0; chunk < Parallel.CHUNKS; chunk++) {
            chunks[chunk] = new Chunk();
        }
    }

    void clear() {
        count = 0;
    }

    /**
     * A boarding of the round: its departure event, how many days later than the arrival boarded from it leaves (0 or
     * 1), the journey's minutes at the departure and the label boarded from, {@link LabelArena#NONE} for a first ride.
     */
    void add(int departureEvent, int extraDays, int minutes, int previousLabel) {
        if (count == departures.length) grow(count + 1);
        set(count++, departureEvent, extraDays, minutes, previousLabel);
    }

    private void set(int boarding, int departureEvent, int extraDays, int minutes, int previousLabel) {
        departures[boarding] = departureEvent << 1 | extraDays;
        trips[boarding] = store.tripOf(departureEvent);
        previous[boarding] = previousLabel;
        boardMinutes[boarding] = PackedMinutes.of(minutes);
    }

    /**
     * The boardings the stations chose, by ascending station and each station's in departure order, after
     * {@link CompactTransferRound#labelBoardedFrom}. Stations copy theirs in parallel and are released.
     */
    void addAll(List<CompactTransferRound.StationBoardings> stations) {
        int[] firstBoarding = new int[stations.size() + 1];
        for (int i = 0; i < stations.size(); i++) {
            firstBoarding[i + 1] = firstBoarding[i] + stations.get(i).count;
        }
        int total = firstBoarding[stations.size()];
        while (departures.length < total) grow(total);
        count = total;
        Parallel.range(stations.size()).forEach(i -> {
            CompactTransferRound.StationBoardings station = stations.get(i);
            for (int boarding = 0, at = firstBoarding[i]; boarding < station.count; boarding++, at++) {
                set(at, station.departureEvent(boarding), station.extraDays(boarding), station.boardMinutes[boarding],
                        station.from[boarding]);
            }
            station.release();
        });
    }

    long sizeBytes() {
        long perBoarding = 4L * Integer.BYTES + 3 * Character.BYTES;
        long offers = Arrays.stream(chunks).mapToLong(chunk -> chunk.offers.length).sum() * Long.BYTES;
        return (long) departures.length * perBoarding + offers
                + (long) fewerMinutes.length * 2 * Integer.BYTES;
    }

    /**
     * Rides the boardings added since {@link #clear}: records the trips' progress, offers each station the round's
     * candidates in boarding order, and gives the next round a row per ride unless this is the last round. Returns the
     * stop arrivals recorded, the start station's left out.
     */
    long rideAll(Round round, StationCandidatesFlat candidates, IntList roundStations, RoundRides rides) {
        int firstStation = round.network().firstStation();
        Parallel.range(round.network().endStation() - firstStation).forEach(i -> {
            int station = firstStation + i;
            fewerMinutes[station] = candidates.fastestBefore(station);
            offeredMinutes[station] = Integer.MAX_VALUE;
        });
        for (Chunk chunk : chunks) {
            chunk.boardings.clear();
        }
        for (int boarding = 0; boarding < count; boarding++) {
            chunks[trips[boarding] % Parallel.CHUNKS].boardings.add(boarding);
        }
        Parallel.range(Parallel.CHUNKS).forEach(this::claimTrips);
        for (Chunk chunk : chunks) {
            chunk.firstSlot = progress.allocate(chunk.slotCount);
        }
        Parallel.range(Parallel.CHUNKS).forEach(chunk -> rideChunk(chunks[chunk], round));
        long stopArrivals = 0;
        for (Chunk chunk : chunks) {
            stopArrivals += chunk.stopArrivals;
        }
        for (int boarding = 0; boarding < count; boarding++) {
            offer(boarding, round, candidates, roundStations);
            // Nothing boards from the last round's arrivals
            if (recordedStops[boarding] > 0 && round.transfers() < round.maxTransfers()) {
                rides.add(boardEvent(boarding), previous[boarding], boardMinutes[boarding],
                        days(boarding, round.patternDays()), recordedStops[boarding]);
            }
        }
        return stopArrivals;
    }

    /** Claims the trips the chunk's boardings reach first in this search, and counts their slots. */
    private void claimTrips(int chunk) {
        claimTrips(chunks[chunk]);
    }

    private void claimTrips(Chunk chunk) {
        chunk.newTrips.clear();
        chunk.slotCount = 0;
        for (int i = 0; i < chunk.boardings.size(); i++) {
            int trip = trips[chunk.boardings.get(i)];
            if (!progress.claim(trip)) continue;
            chunk.newTrips.add(trip);
            chunk.slotCount += store.endEvent(trip) - store.firstEvent(trip);
        }
    }

    private void rideChunk(Chunk chunk, Round round) {
        for (int i = 0, slot = chunk.firstSlot; i < chunk.newTrips.size(); i++) {
            int trip = chunk.newTrips.get(i);
            progress.place(trip, slot, store.firstEvent(trip), store.endEvent(trip));
            slot += store.endEvent(trip) - store.firstEvent(trip);
        }
        chunk.offerCount = 0;
        chunk.stopArrivals = 0;
        for (int i = 0; i < chunk.boardings.size(); i++) {
            int boarding = chunk.boardings.get(i);
            ride(boarding, chunk, round);
        }
    }

    /**
     * Rides the boarding's trip on, recording each stop until an earlier ride was there no slower on all its days, or
     * the trip leaves a stop at a time that runs on too few days ({@link TimetableStore#isRegularDeparture}). The
     * duration adds each leg's run time and the dwell before it, both clamped at 0.
     */
    private void ride(int boarding, Chunk chunk, Round round) {
        int boardAt = boardEvent(boarding);
        int trip = trips[boarding];
        int endEvent = store.endEvent(trip);
        int slotBase = progress.slot(trip, 0);
        long days = days(boarding, round.patternDays());
        int durationMinutes = boardMinutes[boarding];
        offerStart[boarding] = chunk.offerCount;
        int legMinutes = store.boardLegMinutes(boardAt);
        int event = boardAt + 1;
        for (; event < endEvent; event++) {
            if (legMinutes == TimetableStore.RIDE_ENDS) break;
            durationMinutes += legMinutes;
            legMinutes = store.throughMinutes(event);
            if (progress.reachedNoSlower(slotBase + event, durationMinutes, days)) break;
            progress.record(slotBase + event, durationMinutes, days);
            int station = store.station(event);
            if (station == round.startStation()) continue;
            chunk.stopArrivals++;
            if (durationMinutes < fewerMinutes[station]
                    && durationMinutes - StationCandidatesFlat.MAX_SLOWER_MINUTES <= offeredMinutes[station]) {
                if (durationMinutes < offeredMinutes[station]) {
                    Parallel.minInto(offeredMinutes, station, durationMinutes);
                }
                addOffer(chunk, event, durationMinutes);
            }
        }
        recordedStops[boarding] = (char) (event - boardAt - 1);
        offerCount[boarding] = (char) (chunk.offerCount - offerStart[boarding]);
    }

    /** The boarding's offers to the stations' candidates, as riding it one after the others would. */
    private void offer(int boarding, Round round, StationCandidatesFlat candidates, IntList roundStations) {
        int offers = offerCount[boarding];
        if (offers == 0) return;
        long[] chunkOffers = chunks[trips[boarding] % Parallel.CHUNKS].offers;
        int trip = trips[boarding];
        int firstEvent = store.firstEvent(trip);
        int boardIdx = boardEvent(boarding) - firstEvent;
        long days = days(boarding, round.patternDays());
        for (int i = offerStart[boarding], end = offerStart[boarding] + offers; i < end; i++) {
            int event = (int) (chunkOffers[i] >>> EVENT_SHIFT);
            int minutes = (int) (chunkOffers[i] & MINUTES_MASK);
            int station = store.station(event);
            if (candidates.enter(station, round.transfers())) roundStations.add(station);
            if (!candidates.accepts(station, minutes)) continue;
            int label = labels.add(trip, boardIdx, event - firstEvent, minutes, previous[boarding], days);
            candidates.add(station, label, labels);
        }
    }

    private int boardEvent(int boarding) {
        return departures[boarding] >>> 1;
    }

    /** The days the boarding rides on: those of its trip on which its arrival boarded from catches it. */
    private long days(int boarding, long[] patternDays) {
        long tripDays = patternDays[store.dayPattern(trips[boarding])];
        int from = previous[boarding];
        return from == LabelArena.NONE ? tripDays
                : tripDays & WeekPeriodDays.movedForward(labels.weekPeriodDays(from), departures[boarding] & 1);
    }

    private static void addOffer(Chunk chunk, int event, int minutes) {
        if (chunk.offerCount == chunk.offers.length) {
            int capacity = ScratchCapacity.grown(chunk.offers.length, chunk.offerCount + 1);
            chunk.offers = Arrays.copyOf(chunk.offers, capacity);
        }
        chunk.offers[chunk.offerCount++] = (long) event << EVENT_SHIFT | minutes;
    }

    private void grow(int minCapacity) {
        int capacity = ScratchCapacity.grown(departures.length, minCapacity);
        departures = Arrays.copyOf(departures, capacity);
        trips = Arrays.copyOf(trips, capacity);
        previous = Arrays.copyOf(previous, capacity);
        boardMinutes = Arrays.copyOf(boardMinutes, capacity);
        recordedStops = Arrays.copyOf(recordedStops, capacity);
        offerStart = Arrays.copyOf(offerStart, capacity);
        offerCount = Arrays.copyOf(offerCount, capacity);
    }
}

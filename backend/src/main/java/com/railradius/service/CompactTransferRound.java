package com.railradius.service;

import com.railradius.util.GtfsTime;

import java.util.Arrays;
import java.util.List;

/**
 * The transfer part of a round of {@link CompactReachabilitySearch}: the arrivals of the previous round's
 * {@link RoundRides}, minus those a faster ride of their round overtook, grouped by station index, and what each
 * station's departures board from them. Stations choose in parallel. A station's sorted arrivals and transfer windows
 * live only while it chooses, so the round keeps about 8 bytes per arrival. Only the arrivals boarded from get a
 * label ({@link #labelBoardedFrom}).
 */
final class CompactTransferRound {

    private static final int SAME_DAY = 0;
    private static final int NEXT_DAY = 1;
    private static final int SECONDS_SHIFT = Integer.SIZE;
    private static final long POSITION_MASK = 0xFFFF_FFFFL;
    // A grouped arrival is its ride << RIDE_SHIFT | its stops after the board event << MINUTES_BITS | the minutes
    // since boarding; a ride index fits the 31 bits left
    private static final int MINUTES_BITS = 18;
    private static final int STOPS_BITS = 15;
    private static final int RIDE_SHIFT = MINUTES_BITS + STOPS_BITS;
    // record >>> WORD_SHIFT is the record's word in dropped
    private static final int WORD_SHIFT = 6;

    /** The days a search boards its trips on and its wait window. */
    record Parameters(TripDays tripDays, int minWaitSeconds, int maxWaitSeconds) {}

    /**
     * The longest wait past midnight a search allows: its max wait, at most the longest that
     * {@link GtfsTime#diffMinutes} counts as crossing midnight, so a journey's minutes count the wait as it is.
     */
    static int overnightMaxWaitSeconds(int maxWaitSeconds) {
        return Math.min(maxWaitSeconds, GtfsTime.MAX_OVERNIGHT_GAP_SECONDS);
    }

    /**
     * What one station boards, in departure order, and what choosing it took. A round can board ~10 M times on the
     * full data and holds them until it rides them, so a boarding is two ints and a char: its departure event with
     * whether the wait passes midnight, the arrival boarded from and the journey's minutes up to the departure. Its
     * days follow from those ({@link #boardDays}); working out the minutes again would read three more arrays of the
     * label per boarding, which made a large search ~8 % slower. Several departures board from one arrival, so the
     * station lists the arrivals it boards from once each.
     */
    static final class StationBoardings {

        private static final int INITIAL_CAPACITY = 8;
        // Most stations board nothing; growing copies, so they can share these
        private static final int[] NO_INTS = new int[0];
        private static final char[] NO_MINUTES = new char[0];

        int count;
        // departure event << 1 | extra days (0 or 1)
        private int[] departures = NO_INTS;
        // The arrival boarded from as an index into fromPositions, until labelBoardedFrom makes it the arrival's label
        int[] from = NO_INTS;
        char[] boardMinutes = NO_MINUTES;
        // The grouped positions of the arrivals boarded from, each once
        private int[] fromPositions = NO_INTS;
        private int fromCount;
        int departureCount;
        int fallbacks;

        int departureEvent(int boarding) {
            return departures[boarding] >>> 1;
        }

        /** How many days later than the arrival boarded from the departure leaves: 0, or 1 past midnight. */
        int extraDays(int boarding) {
            return departures[boarding] & 1;
        }

        private void add(int departureEvent, int extraDays, int fromIndex, int minutes) {
            if (count == departures.length) resize(Math.max(INITIAL_CAPACITY, count * 2));
            departures[count] = departureEvent << 1 | extraDays;
            from[count] = fromIndex;
            boardMinutes[count] = PackedMinutes.of(minutes);
            count++;
        }

        /** Returns the arrival's index into fromPositions. */
        private int addFrom(int position) {
            if (fromCount == fromPositions.length) {
                fromPositions = Arrays.copyOf(fromPositions, Math.max(INITIAL_CAPACITY, fromCount * 2));
            }
            fromPositions[fromCount] = position;
            return fromCount++;
        }

        /** Every station's boardings wait until the round rides them, so they shouldn't hold spare room. */
        private void trimToSize() {
            if (count < departures.length) resize(count);
            if (fromCount < fromPositions.length) fromPositions = Arrays.copyOf(fromPositions, fromCount);
        }

        /** Once ridden, so the round holds only the boardings it has yet to ride. */
        void release() {
            departures = NO_INTS;
            from = NO_INTS;
            boardMinutes = NO_MINUTES;
            fromPositions = NO_INTS;
        }

        private void resize(int capacity) {
            departures = Arrays.copyOf(departures, capacity);
            from = Arrays.copyOf(from, capacity);
            boardMinutes = Arrays.copyOf(boardMinutes, capacity);
        }
    }

    /** One station's arrivals sorted by arrival time, with each one's grouped position, while the station chooses. */
    private record StationArrivals(int[] positions, int[] trips, TransferWindowInts.Arrivals arrivals) {}

    private final TimetableStore store;
    private final LabelArena labels;
    private final TripProgressFlat progress;
    private final RoundRides rides;
    private final ProductiveLimits limits;
    // Per station index: the first position of its arrivals in grouped; one more entry for the end
    private final int[] stationStart;
    // Per chunk of rides and station: how many of its arrivals the station gets, then where they start
    private int[][] chunkNext;
    private final IntList stations = new IntList();
    // The round's arrivals, each station's together, in the order they came
    private long[] grouped = new long[0];
    // A bit per record of the rides: whether its arrival is left out, being overtaken or at the start station
    private long[] dropped = new long[0];

    CompactTransferRound(TimetableStore store, LabelArena labels, TripProgressFlat progress, RoundRides rides,
                         ProductiveLimits limits) {
        this.store = store;
        this.labels = labels;
        this.progress = progress;
        this.rides = rides;
        this.limits = limits;
        this.stationStart = new int[store.stations().size() + 1];
    }

    /** What each station boards from the arrivals of the rides, by ascending station index. */
    List<StationBoardings> boardings(int startStation, StoreNetworks.Network network, Parameters parameters) {
        groupByStation(startStation, network);
        return Parallel.range(stations.size())
                .mapToObj(i -> boardingsAt(stations.get(i), parameters))
                .toList();
    }

    /** Marks, for the arena's next trim, the label each boarded-from arrival's ride boarded from, and its chain. */
    void keepBoardedFrom(List<StationBoardings> boarded, LabelArena arena) {
        for (StationBoardings station : boarded) {
            for (int i = 0; i < station.fromCount; i++) {
                int previous = rides.previous(rideOf(grouped[station.fromPositions[i]]));
                if (previous != LabelArena.NONE) arena.keepWithEarlierRides(previous);
            }
        }
    }

    /**
     * After the arena's trim: gives each arrival boarded from a label, the stations' in station order, and makes the
     * boardings point to the labels. Stations write only their own labels, so they do it in parallel.
     */
    void labelBoardedFrom(List<StationBoardings> boarded) {
        int[] firstLabel = new int[boarded.size()];
        int fromTotal = 0;
        for (int i = 0; i < boarded.size(); i++) {
            firstLabel[i] = fromTotal;
            fromTotal += boarded.get(i).fromCount;
        }
        int first = labels.reserve(fromTotal);
        Parallel.range(boarded.size()).forEach(i -> label(boarded.get(i), first + firstLabel[i]));
    }

    long sizeBytes() {
        long chunkBytes = chunkNext == null ? 0 : (long) Parallel.CHUNKS * stationStart.length * Integer.BYTES;
        return (long) stationStart.length * Integer.BYTES + chunkBytes + (long) grouped.length * Long.BYTES
                + (long) dropped.length * Long.BYTES;
    }

    private void label(StationBoardings station, int firstLabel) {
        for (int i = 0; i < station.fromCount; i++) {
            long arrival = grouped[station.fromPositions[i]];
            int ride = rideOf(arrival);
            int boardEvent = rides.boardEvent(ride);
            int trip = store.tripOf(boardEvent);
            int boardIdx = boardEvent - store.firstEvent(trip);
            int previous = rides.previous(ride);
            labels.set(firstLabel + i, trip, boardIdx, boardIdx + stopsOf(arrival), durationMinutes(arrival),
                    previous == LabelArena.NONE ? LabelArena.NONE : labels.trimmedIndex(previous), rides.days(ride));
        }
        for (int i = 0; i < station.count; i++) {
            station.from[i] += firstLabel;
        }
    }

    /**
     * Arrivals at the start station are left out: a round never offers them. Overtaking is checked before this round
     * lowers any best durations, so only same-round overtaking drops an arrival.
     */
    private void groupByStation(int startStation, StoreNetworks.Network network) {
        int words = (rides.recordCount() + Long.SIZE - 1) >>> WORD_SHIFT;
        if (dropped.length < words) {
            dropped = new long[words];
        } else {
            Arrays.fill(dropped, 0, words, 0L);
        }
        Parallel.range(rides.size()).forEach(ride -> markDropped(ride, startStation));
        // A stable counting sort by station in chunks of rides: each chunk counts its arrivals per station, so it
        // knows where in each station's run its own go. Only the start's network's stations get arrivals
        int firstStation = network.firstStation();
        int endStation = network.endStation();
        int[][] chunkNext = chunkCounts();
        Parallel.range(Parallel.CHUNKS).forEach(chunk -> countChunk(chunk, chunkNext[chunk], network));
        Parallel.range(endStation - firstStation).forEach(i -> {
            int station = firstStation + i;
            int total = 0;
            for (int[] next : chunkNext) {
                int chunkCount = next[station];
                next[station] = total;
                total += chunkCount;
            }
            stationStart[station + 1] = total;
        });
        stationStart[firstStation] = 0;
        for (int station = firstStation; station < endStation; station++) {
            stationStart[station + 1] += stationStart[station];
        }
        int kept = stationStart[endStation];
        if (grouped.length < kept) grouped = new long[kept];
        Parallel.range(Parallel.CHUNKS).forEach(chunk -> groupChunk(chunk, chunkNext[chunk]));
        stations.clear();
        for (int station = firstStation; station < endStation; station++) {
            if (stationStart[station + 1] > stationStart[station]) stations.add(station);
        }
    }

    private int[][] chunkCounts() {
        if (chunkNext == null) chunkNext = new int[Parallel.CHUNKS][stationStart.length - 1];
        return chunkNext;
    }

    private int chunkStart(int chunk) {
        return (int) ((long) rides.size() * chunk / Parallel.CHUNKS);
    }

    /** The chunk's kept arrivals per station of the network's range. */
    private void countChunk(int chunk, int[] counts, StoreNetworks.Network network) {
        Arrays.fill(counts, network.firstStation(), network.endStation(), 0);
        for (int ride = chunkStart(chunk), last = chunkStart(chunk + 1); ride < last; ride++) {
            int end = rides.recordStart(ride + 1);
            for (int record = rides.recordStart(ride), event = rides.boardEvent(ride) + 1; record < end;
                 record++, event++) {
                if (!isDropped(record)) counts[store.station(event)]++;
            }
        }
    }

    /** Puts the chunk's kept arrivals in their stations' runs; next holds where its own start in each run. */
    private void groupChunk(int chunk, int[] next) {
        for (int ride = chunkStart(chunk), last = chunkStart(chunk + 1); ride < last; ride++) {
            int boardEvent = rides.boardEvent(ride);
            int end = rides.recordStart(ride + 1);
            int minutes = 0;
            for (int record = rides.recordStart(ride), event = boardEvent + 1; record < end; record++, event++) {
                minutes += store.rideLegMinutes(boardEvent, event - 1);
                if (isDropped(record)) continue;
                int station = store.station(event);
                grouped[stationStart[station] + next[station]++] = arrival(ride, event - boardEvent, minutes);
            }
        }
    }

    /** Sets the bits of the ride's dropped records, a word at a time. Rides do it in parallel. */
    private void markDropped(int ride, int startStation) {
        int boardEvent = rides.boardEvent(ride);
        int trip = store.tripOf(boardEvent);
        long days = rides.days(ride);
        int minutes = rides.boardMinutes(ride);
        int end = rides.recordStart(ride + 1);
        long bits = 0;
        for (int record = rides.recordStart(ride), event = boardEvent + 1; record < end; record++, event++) {
            minutes += store.rideLegMinutes(boardEvent, event - 1);
            int station = store.station(event);
            if (station == startStation || minutes >= limits.feedLimit(station)
                    || progress.reachedFaster(progress.slot(trip, event), minutes, days)) {
                bits |= 1L << record;
            }
            boolean wordEnds = record + 1 == end || ((record + 1) & (Long.SIZE - 1)) == 0;
            if (wordEnds && bits != 0) {
                // Rides mark their records in parallel, and a word can hold records of two rides
                Parallel.orInto(dropped, record >>> WORD_SHIFT, bits);
                bits = 0;
            }
        }
    }

    private boolean isDropped(int record) {
        return (dropped[record >>> WORD_SHIFT] & 1L << record) != 0;
    }

    private StationBoardings boardingsAt(int station, Parameters parameters) {
        StationArrivals arrivals = sortedArrivals(stationStart[station], stationStart[station + 1]);
        int count = arrivals.positions().length;
        TransferWindowInts sameDay = new TransferWindowInts(arrivals.arrivals(), new int[count], SAME_DAY,
                parameters.tripDays().horizon(), parameters.minWaitSeconds(), parameters.maxWaitSeconds());
        TransferWindowInts overnight = new TransferWindowInts(arrivals.arrivals(), new int[count], NEXT_DAY,
                parameters.tripDays().horizon(), parameters.minWaitSeconds(),
                overnightMaxWaitSeconds(parameters.maxWaitSeconds()));
        StationBoardings boardings = new StationBoardings();
        // Per sorted arrival: its index into the boardings' fromPositions, -1 while nothing boards from it
        int[] fromIndex = new int[count];
        Arrays.fill(fromIndex, -1);
        // Only departures some arrival catches, the same day or after midnight: those sorted before the others
        int[] arrivalSeconds = arrivals.arrivals().arrivalSeconds();
        int firstArrival = arrivalSeconds[0];
        int lastArrival = arrivalSeconds[count - 1];
        int overnightFrom = firstArrival + parameters.minWaitSeconds() - GtfsTime.SECONDS_PER_DAY;
        int overnightTo = lastArrival + overnightMaxWaitSeconds(parameters.maxWaitSeconds()) - GtfsTime.SECONDS_PER_DAY;
        int sameDayFrom = firstArrival + parameters.minWaitSeconds();
        int sameDayTo = lastArrival + parameters.maxWaitSeconds();
        int shortestMinutes = Integer.MAX_VALUE;
        long arrivalDays = 0;
        for (int i = 0; i < count; i++) {
            shortestMinutes = Math.min(shortestMinutes,
                    (arrivalSeconds[i] - arrivals.arrivals().startSeconds()[i]) / GtfsTime.SECONDS_PER_MINUTE);
            arrivalDays |= arrivals.arrivals().days()[i];
        }
        // The days any boarding here can ride on, the same day or after midnight
        long catchableDays = arrivalDays | parameters.tripDays().horizon().movedForward(arrivalDays, NEXT_DAY);
        int departuresEnd = store.departuresEnd(station);
        int scanned = 0;
        int position = store.firstDepartureAt(station, overnightFrom);
        for (; position < departuresEnd; position++) {
            int departureSeconds = store.departureSecondsAt(position);
            if (departureSeconds > overnightTo) {
                if (departureSeconds >= sameDayFrom) break;
                position = Math.max(position, store.firstDepartureAt(station, sameDayFrom)) - 1;
                overnightTo = Integer.MIN_VALUE;
                continue;
            }
            scanned++;
            board(position, departureSeconds, shortestMinutes, catchableDays, arrivals, sameDay, overnight,
                    parameters.tripDays(), fromIndex, boardings);
        }
        for (; position < departuresEnd && store.departureSecondsAt(position) <= sameDayTo; position++) {
            scanned++;
            board(position, store.departureSecondsAt(position), shortestMinutes, catchableDays, arrivals, sameDay,
                    overnight, parameters.tripDays(), fromIndex, boardings);
        }
        boardings.trimToSize();
        boardings.departureCount = scanned;
        boardings.fallbacks = sameDay.fallbackCount() + overnight.fallbackCount();
        return boardings;
    }

    /**
     * Stable (Search semantics contract): equal times keep the order the arrivals came in, which is their grouped
     * order, so sorting by arrival seconds and then grouped position does it.
     */
    private StationArrivals sortedArrivals(int from, int to) {
        TransferWindowInts.Arrivals arrivals = TransferWindowInts.Arrivals.ofCapacity(to - from);
        long[] days = arrivals.days();
        for (int i = 0; i < days.length; i++) {
            days[i] = (long) arrivalSeconds(grouped[from + i]) << SECONDS_SHIFT | (from + i);
        }
        Arrays.sort(days);
        int[] positions = new int[days.length];
        int[] trips = new int[days.length];
        for (int i = 0; i < days.length; i++) {
            int position = (int) (days[i] & POSITION_MASK);
            int seconds = (int) (days[i] >>> SECONDS_SHIFT);
            long arrival = grouped[position];
            positions[i] = position;
            trips[i] = tripOf(arrival);
            arrivals.arrivalSeconds()[i] = seconds;
            arrivals.startSeconds()[i] = seconds - durationMinutes(arrival) * GtfsTime.SECONDS_PER_MINUTE;
            days[i] = rides.days(rideOf(arrival));
        }
        return new StationArrivals(positions, trips, arrivals);
    }

    /**
     * Boards the departure from the arrival that catches it with the shortest journey so far, then from slower ones
     * only for days of the departing trip that no faster one runs on (B33).
     */
    private void board(int position, int departureSeconds, int shortestMinutes, long catchableDays,
                       StationArrivals arrivals, TransferWindowInts sameDay, TransferWindowInts overnight,
                       TripDays tripDays, int[] fromIndex, StationBoardings boardings) {
        int event = store.departureEventAt(position);
        int legMinutes = store.boardLegMinutes(event);
        if (legMinutes == TimetableStore.RIDE_ENDS) return;
        int limit = limits.boardLimit(event);
        // No arrival boards with fewer minutes than its journey took so far
        if (limit <= shortestMinutes) return;
        int nextTrip = store.tripOf(event);
        long nextDays = tripDays.of(nextTrip);
        long catchable = nextDays & catchableDays;
        if (catchable == 0) return;
        // What earlier rounds left at the trip's next stop: riding only lowers it, so it holds while stations choose
        int reachedMinutes = Integer.MAX_VALUE;
        long reachedDays = 0;
        if (progress.reached(nextTrip)) {
            int slot = progress.slot(nextTrip, event + 1);
            reachedMinutes = progress.durationAt(slot);
            reachedDays = progress.reachedDaysAt(slot);
        }
        long served = 0;
        while ((nextDays & ~served) != 0) {
            int sameDayHead = sameDay.headFor(departureSeconds);
            int overnightHead = overnight.headFor(departureSeconds);
            if (sameDayHead < 0 && overnightHead < 0) return;
            // The heads board with the fewest minutes any arrival can: if that can't ride on, nothing can
            int fewestMinutes = Math.min(minutesOrMax(arrivals, sameDayHead, departureSeconds),
                    minutesOrMax(arrivals, overnightHead, departureSeconds));
            if (fewestMinutes >= limit
                    || reachedMinutes <= fewestMinutes + legMinutes && (catchable & ~reachedDays) == 0) {
                return;
            }
            int sameDayFrom = sameDay.bestFor(departureSeconds, nextDays, served);
            int overnightFrom = overnight.bestFor(departureSeconds, nextDays, served);
            int sameDayMinutes = minutesOrMax(arrivals, sameDayFrom, departureSeconds);
            int overnightMinutes = minutesOrMax(arrivals, overnightFrom, departureSeconds);
            if (sameDayFrom < 0 && overnightFrom < 0) return;
            // Overnight wins only when it is strictly shorter
            boolean overnightWins = overnightMinutes < sameDayMinutes;
            int from = overnightWins ? overnightFrom : sameDayFrom;
            int extraDays = overnightWins ? NEXT_DAY : SAME_DAY;
            int minutes = overnightWins ? overnightMinutes : sameDayMinutes;
            long rideDays = nextDays & tripDays.horizon().movedForward(arrivals.arrivals().days()[from], extraDays);
            served |= rideDays;
            // Later arrivals board with no fewer minutes
            if (minutes >= limit) return;
            // Staying on this trip beats changing onto it from any arrival. A ride that can't record the trip's next
            // stop records nothing, so it is not boarded and its arrival needs no label; on the full data that drops
            // most of a large search's boardings
            boolean ridesOn = reachedMinutes > minutes + legMinutes || (rideDays & ~reachedDays) != 0;
            if (arrivals.trips()[from] != nextTrip && ridesOn) {
                if (fromIndex[from] < 0) fromIndex[from] = boardings.addFrom(arrivals.positions()[from]);
                boardings.add(event, extraDays, fromIndex[from], minutes);
            }
        }
    }

    /** {@link #boardingMinutes} of the arrival at this sorted position; {@link Integer#MAX_VALUE} for none (-1). */
    private static int minutesOrMax(StationArrivals arrivals, int position, int departureSeconds) {
        return position < 0 ? Integer.MAX_VALUE : boardingMinutes(arrivals, position, departureSeconds);
    }




    /** Journey time up to the departure, the wait included. The journey started whole minutes before the arrival. */
    private static int boardingMinutes(StationArrivals arrivals, int position, int departureSeconds) {
        int arrivalSeconds = arrivals.arrivals().arrivalSeconds()[position];
        return (arrivalSeconds - arrivals.arrivals().startSeconds()[position]) / GtfsTime.SECONDS_PER_MINUTE
                + GtfsTime.diffMinutes(arrivalSeconds, departureSeconds);
    }

    private long arrival(int ride, int stops, int minutes) {
        if (stops >= 1 << STOPS_BITS || minutes >= 1 << MINUTES_BITS) {
            throw new IllegalStateException("Ride " + ride + " of trip " + store.tripOf(rides.boardEvent(ride))
                    + " is too long to group: " + stops + " stops, " + minutes + " minutes");
        }
        return (long) ride << RIDE_SHIFT | (long) stops << MINUTES_BITS | minutes;
    }

    private static int rideOf(long arrival) {
        return (int) (arrival >>> RIDE_SHIFT);
    }

    private static int stopsOf(long arrival) {
        return (int) (arrival >>> MINUTES_BITS) & ((1 << STOPS_BITS) - 1);
    }

    private int durationMinutes(long arrival) {
        return rides.boardMinutes(rideOf(arrival)) + (int) (arrival & ((1 << MINUTES_BITS) - 1));
    }

    private int arrivalSeconds(long arrival) {
        return store.arrivalSeconds(rides.boardEvent(rideOf(arrival)) + stopsOf(arrival));
    }

    private int tripOf(long arrival) {
        return store.tripOf(rides.boardEvent(rideOf(arrival)));
    }
}

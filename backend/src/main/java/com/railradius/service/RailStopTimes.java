package com.railradius.service;

import com.railradius.service.RareTrainFilter.FirstDeparture;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.zip.ZipFile;

/**
 * The rows of stop_times.txt that belong to a feed's rail trips, in the order of the file and as numbers in arrays, so
 * the file is read once although {@link RareTrainFilter} needs every trip's first departure before the trips are built.
 * Rows without a stop are left out. Of the trips that a not-rail rule dropped it has each stop once, where it first
 * turned up.
 */
@Slf4j
final class RailStopTimes {

    private static final int ROWS_PER_CHUNK = 1 << 14;
    // Bits next to those of StopAccess: a blank time is no time, but midnight for the first departure
    private static final int NO_ARRIVAL = 4;
    private static final int NO_DEPARTURE = 8;

    /** Consecutive rows, a fixed number of them, by column. */
    private static final class Chunk {
        private final int[] stop = new int[ROWS_PER_CHUNK];
        private final int[] sequence = new int[ROWS_PER_CHUNK];
        private final int[] arrivalSeconds = new int[ROWS_PER_CHUNK];
        private final int[] departureSeconds = new int[ROWS_PER_CHUNK];
        private final byte[] flags = new byte[ROWS_PER_CHUNK];
    }

    private final KnownIds trips;
    // The trips from here on are the ones a not-rail rule dropped
    private final int railTripCount;
    private final GtfsCsvReader.SharedTexts stops = new GtfsCsvReader.SharedTexts();
    private final List<Chunk> chunks = new ArrayList<>();
    private int rowCount;
    // Rows that follow each other in one trip: its index, and the first row of the run
    private int[] runTrips = new int[ROWS_PER_CHUNK];
    private int[] runStarts = new int[ROWS_PER_CHUNK];
    private int runCount;
    private long otherRowCount;

    private RailStopTimes(Collection<String> railTrips, Collection<String> notRailTrips) {
        List<String> ids = new ArrayList<>(railTrips);
        ids.addAll(notRailTrips);
        trips = new KnownIds(ids);
        railTripCount = railTrips.size();
    }

    static RailStopTimes read(ZipFile zipFile, Collection<String> railTrips, Collection<String> notRailTrips)
            throws IOException {
        RailStopTimes rows = new RailStopTimes(railTrips, notRailTrips);
        BitSet stopsOfNotRailTrips = new BitSet();
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "stop_times.txt")) {
            int tripCol = csv.column("trip_id");
            int arrivalCol = csv.column("arrival_time");
            int departureCol = csv.column("departure_time");
            int stopCol = csv.column("stop_id");
            int sequenceCol = csv.column("stop_sequence");
            int pickupCol = csv.column("pickup_type");
            int dropOffCol = csv.column("drop_off_type");
            while (csv.next()) {
                int trip = csv.indexIn(tripCol, rows.trips);
                if (trip == KnownIds.UNKNOWN) {
                    rows.otherRowCount++;
                    continue;
                }
                int stop = csv.numberIn(stopCol, rows.stops);
                if (stop < 0) continue;
                if (trip >= rows.railTripCount) {
                    if (stopsOfNotRailTrips.get(stop)) continue;
                    stopsOfNotRailTrips.set(stop);
                }
                int flags = StopAccess.of(csv.number(pickupCol), csv.number(dropOffCol))
                        | (csv.isBlank(arrivalCol) ? NO_ARRIVAL : 0) | (csv.isBlank(departureCol) ? NO_DEPARTURE : 0);
                rows.add(trip, stop, csv.number(sequenceCol), csv.seconds(arrivalCol), csv.seconds(departureCol),
                        (byte) flags);
            }
        }
        log.info("  Stop times: {} rows of rail trips kept, {} of other trips skipped", rows.rowCount,
                rows.otherRowCount);
        return rows;
    }

    private void add(int trip, int stop, int sequence, int arrivalSeconds, int departureSeconds, byte flags) {
        if (runCount == 0 || runTrips[runCount - 1] != trip) {
            if (runCount == runTrips.length) {
                runTrips = Arrays.copyOf(runTrips, runCount * 2);
                runStarts = Arrays.copyOf(runStarts, runCount * 2);
            }
            runTrips[runCount] = trip;
            runStarts[runCount++] = rowCount;
        }
        int at = rowCount++ % ROWS_PER_CHUNK;
        if (at == 0) chunks.add(new Chunk());
        Chunk chunk = chunks.getLast();
        chunk.stop[at] = stop;
        chunk.sequence[at] = sequence;
        chunk.arrivalSeconds[at] = arrivalSeconds;
        chunk.departureSeconds[at] = departureSeconds;
        chunk.flags[at] = flags;
    }

    private int runEnd(int run) {
        return run + 1 < runCount ? runStarts[run + 1] : rowCount;
    }

    /**
     * Raw trip ID -> first stop and departure of each rail trip: its row with the lowest stop_sequence, the first of
     * them in the file. A blank departure counts as midnight.
     */
    Map<String, FirstDeparture> firstDepartures() {
        int[] firstRows = new int[railTripCount];
        Arrays.fill(firstRows, -1);
        for (int run = 0; run < runCount; run++) {
            int trip = runTrips[run];
            if (trip >= railTripCount) continue;
            for (int row = runStarts[run]; row < runEnd(run); row++) {
                if (firstRows[trip] < 0 || sequence(row) < sequence(firstRows[trip])) firstRows[trip] = row;
            }
        }
        Map<String, FirstDeparture> firstDepartures = HashMap.newHashMap(railTripCount);
        for (int trip = 0; trip < railTripCount; trip++) {
            if (firstRows[trip] < 0) continue;
            Chunk chunk = chunks.get(firstRows[trip] / ROWS_PER_CHUNK);
            int at = firstRows[trip] % ROWS_PER_CHUNK;
            firstDepartures.put(trips.id(trip),
                    new FirstDeparture(stops.get(chunk.stop[at]), chunk.departureSeconds[at]));
        }
        return firstDepartures;
    }

    /**
     * Hands on the rows in the order of the file: those of rail trips that pass {@code isKept} to the batcher, and the
     * stops of not-rail trips, with the raw trip ID first, to {@code notRailStop}.
     */
    void replay(Predicate<String> isKept, TripRowBatcher batcher, BiConsumer<String, String> notRailStop) {
        for (int run = 0; run < runCount; run++) {
            String tripId = trips.id(runTrips[run]);
            if (runTrips[run] >= railTripCount) {
                for (int row = runStarts[run]; row < runEnd(run); row++) {
                    notRailStop.accept(tripId, stopId(stop(row)));
                }
            } else if (isKept.test(tripId)) {
                batcher.add(tripId, runStarts[run], runEnd(run));
            }
        }
    }

    /** The number of the row's stop, below {@link #stopCount}; two numbers may be of one stop. */
    int stop(int row) {
        return chunk(row).stop[row % ROWS_PER_CHUNK];
    }

    int stopCount() {
        return stops.count();
    }

    /** The raw ID of a stop by its number. */
    String stopId(int stop) {
        return stops.get(stop);
    }

    int sequence(int row) {
        return chunk(row).sequence[row % ROWS_PER_CHUNK];
    }

    /** {@link UntimedStops#NO_TIME} for a blank time. */
    int arrivalSeconds(int row) {
        Chunk chunk = chunk(row);
        int at = row % ROWS_PER_CHUNK;
        return (chunk.flags[at] & NO_ARRIVAL) != 0 ? UntimedStops.NO_TIME : chunk.arrivalSeconds[at];
    }

    /** {@link UntimedStops#NO_TIME} for a blank time. */
    int departureSeconds(int row) {
        Chunk chunk = chunk(row);
        int at = row % ROWS_PER_CHUNK;
        return (chunk.flags[at] & NO_DEPARTURE) != 0 ? UntimedStops.NO_TIME : chunk.departureSeconds[at];
    }

    /** The row's {@link StopAccess}. */
    byte access(int row) {
        return (byte) (chunk(row).flags[row % ROWS_PER_CHUNK] & StopAccess.CLOSED);
    }

    private Chunk chunk(int row) {
        return chunks.get(row / ROWS_PER_CHUNK);
    }
}

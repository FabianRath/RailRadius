package com.railradius.service;

import com.railradius.dto.AppliedStationOverride;
import com.railradius.dto.RemovedStation;
import com.railradius.model.Station;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.zip.CRC32C;

/**
 * A parsed feed as a file: a {@link BinaryBlocks} file whose hash is the feed's {@link FeedKey}, with all that is small
 * as one block of JSON and then its trips as they are in memory, followed by a checksum of all of it. Nothing is read
 * out of a file before its checksum is found right: a damaged length could ask for an array of any size.
 */
final class ParsedFeedFile {

    // BinaryBlocks asks for one; the key holds this class, so a new layout needs no new number
    private static final int FORMAT_VERSION = 1;
    private static final int CHECKSUM_BYTES = Long.BYTES;
    private static final int CHUNK_BYTES = 1 << 16;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** A feed with when it was parsed and what was warned of then. */
    record Entry(ParsedFeed feed, Instant parsedAt, List<FeedWarnings.Warning> warnings) {}

    /**
     * @param timespan         null for a feed without a calendar
     * @param translatedNames  lists in place of sets, as their order counts
     */
    private record Details(Instant parsedAt, ParsedFeed.BuildDays days, List<FeedWarnings.Warning> warnings,
                           List<AppliedStationOverride> appliedOverrides, FeedTimespan timespan, int minRunningDays,
                           List<Station> stations, List<SeatTransfers.Pair> seatTransfers,
                           List<RemovedStation> removed, LinkedHashMap<String, List<String>> translatedNames,
                           Map<String, Integer> changeMinutes) {}

    private ParsedFeedFile() {
    }

    static void write(Path file, byte[] key, Entry entry) throws IOException {
        ParsedFeed feed = entry.feed();
        LinkedHashMap<String, List<String>> names = new LinkedHashMap<>();
        feed.translatedNames().forEach((id, stationNames) -> names.put(id, List.copyOf(stationNames)));
        Details details = new Details(entry.parsedAt(), feed.days(), entry.warnings(), feed.appliedOverrides(),
                feed.timespan().orElse(null), feed.minRunningDays(), feed.trips().stations(),
                feed.trips().seatTransfers(), feed.removed(), names, feed.changeMinutes());
        try (BinaryBlocks.Writer out = new BinaryBlocks.Writer(file, FORMAT_VERSION, key)) {
            out.bytes(JSON.writeValueAsBytes(details));
            writeColumns(out, feed.trips().columns());
            writeEdges(out, feed.trips().edges());
        }
        long checksum = checksum(file, Files.size(file));
        Files.write(file, ByteBuffer.allocate(CHECKSUM_BYTES).putLong(checksum).array(), StandardOpenOption.APPEND);
    }

    /**
     * Empty if the file is of another key.
     *
     * @throws IOException      if it can't be read or its checksum is wrong
     * @throws RuntimeException if its content is not what this code wrote
     */
    static Optional<Entry> read(Path file, byte[] key) throws IOException {
        checkChecksum(file);
        try (BinaryBlocks.Reader in = new BinaryBlocks.Reader(file, FORMAT_VERSION)) {
            if (!Arrays.equals(in.hash(), key)) return Optional.empty();
            Details details = JSON.readValue(in.bytes(), Details.class);
            TripColumns columns = readColumns(in);
            StationEdges edges = readEdges(in);
            in.checkAllRead();
            Map<String, Set<String>> names = new LinkedHashMap<>();
            details.translatedNames().forEach((id, stationNames) -> names.put(id, new LinkedHashSet<>(stationNames)));
            ParsedFeed feed = new ParsedFeed(details.appliedOverrides(), Optional.ofNullable(details.timespan()),
                    details.minRunningDays(),
                    new FeedTrips(details.stations(), columns, edges, details.seatTransfers()), details.removed(),
                    names, details.changeMinutes(), details.days());
            return Optional.of(new Entry(feed, details.parsedAt(), details.warnings()));
        }
    }

    private static void checkChecksum(Path file) throws IOException {
        long contentBytes = Files.size(file) - CHECKSUM_BYTES;
        if (contentBytes < 0) throw new IOException("Too short: " + file);
        try (RandomAccessFile in = new RandomAccessFile(file.toFile(), "r")) {
            in.seek(contentBytes);
            if (in.readLong() != checksum(file, contentBytes)) throw new IOException("Damaged: " + file);
        }
    }

    /** CRC-32C of the file's first byteCount bytes. */
    private static long checksum(Path file, long byteCount) throws IOException {
        CRC32C checksum = new CRC32C();
        byte[] chunk = new byte[CHUNK_BYTES];
        try (RandomAccessFile in = new RandomAccessFile(file.toFile(), "r")) {
            for (long left = byteCount; left > 0; ) {
                int count = (int) Math.min(left, chunk.length);
                in.readFully(chunk, 0, count);
                checksum.update(chunk, 0, count);
                left -= count;
            }
        }
        return checksum.getValue();
    }

    private static void writeColumns(BinaryBlocks.Writer out, TripColumns trips) throws IOException {
        // Only later steps join trains; a parse that did would lose it here
        if (!trips.earlierHeadsigns.isEmpty() || !trips.legRouteNames.isEmpty()) {
            throw new IllegalStateException("Trips joined by the parse can't be kept");
        }
        int count = trips.tripCount;
        int stops = trips.stopCount();
        out.ints(new int[] {count});
        out.ints(Arrays.copyOf(trips.idStart, count + 1));
        out.bytes(Arrays.copyOf(trips.idBytes, trips.idStart[count]));
        PackedStrings.of(trips.strings).writeTo(out);
        for (int[] column : List.of(trips.trainNumber, trips.headsign, trips.operator, trips.routeName,
                trips.vehicleRun, trips.dayPattern)) {
            out.ints(Arrays.copyOf(column, count));
        }
        out.bytes(Arrays.copyOf(trips.quality, count));
        trips.dayPatterns.build().writeTo(out);
        out.ints(Arrays.copyOf(trips.firstStop, count + 1));
        for (int[] column : List.of(trips.station, trips.arrival, trips.departure)) {
            out.ints(Arrays.copyOf(column, stops));
        }
        out.bytes(Arrays.copyOf(trips.access, stops));
    }

    /** The columns as written: the arguments are read in the order of {@link #writeColumns}. */
    private static TripColumns readColumns(BinaryBlocks.Reader in) throws IOException {
        TripColumns trips = new TripColumns();
        trips.tripCount = in.ints()[0];
        trips.idStart = in.ints();
        trips.idBytes = in.bytes();
        // Their numbers are not looked up again, as no string is added to a parsed feed's columns
        PackedStrings strings = PackedStrings.readFrom(in);
        for (int string = 0; string < strings.size(); string++) trips.strings.add(strings.get(string));
        trips.trainNumber = in.ints();
        trips.headsign = in.ints();
        trips.operator = in.ints();
        trips.routeName = in.ints();
        trips.vehicleRun = in.ints();
        trips.dayPattern = in.ints();
        trips.quality = in.bytes();
        DayPatterns patterns = DayPatterns.readFrom(in);
        for (int pattern = 0; pattern < patterns.size(); pattern++) trips.dayPatterns.intern(patterns.days(pattern));
        trips.firstStop = in.ints();
        trips.station = in.ints();
        trips.arrival = in.ints();
        trips.departure = in.ints();
        trips.access = in.bytes();
        return trips;
    }

    private static void writeEdges(BinaryBlocks.Writer out, StationEdges edges) throws IOException {
        int[] ends = new int[2 * edges.size()];
        for (int edge = 0; edge < edges.size(); edge++) {
            ends[2 * edge] = edges.from(edge);
            ends[2 * edge + 1] = edges.to(edge);
        }
        out.ints(ends);
    }

    private static StationEdges readEdges(BinaryBlocks.Reader in) throws IOException {
        int[] ends = in.ints();
        StationEdges edges = new StationEdges();
        for (int i = 0; i < ends.length; i += 2) edges.add(ends[i], ends[i + 1]);
        return edges;
    }
}

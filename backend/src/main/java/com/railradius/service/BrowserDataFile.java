package com.railradius.service;

import com.railradius.model.Station;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;

/**
 * The timetable of one region a browser searches on (#9, #258): a {@link BinaryBlocks} file with only what the search
 * and the map need. Its trips, events and stations are numbered from 0 within the region ({@link StoreRegion}): no trip
 * crosses two regions, so a search on it finds what the server's finds from the region's stations. They stand in
 * {@link ContentOrder}.
 * <p>
 * Blocks, nearly all of {@link VarInts}, as small numbers next to each other gzip best: the notice (UTF-8 text: the
 * region, ODbL and the feeds it comes from); how many bytes each station ID shares with the one before, then the rest
 * of each ID, the names and the countries, each as all their text, each one ended by a zero byte (and empty for a
 * missing name or country); latitudes and longitudes as float bits (NaN if missing), the lowest bytes of all first;
 * the {@link Cities} a search can start from (#423): their IDs, how many stations each has, and those;
 * the distinct stop sequences, as each one's stop count and their stations, mostly by their place among the neighbours
 * of the one before ({@link #stationCodes}), and each trip's sequence (#48: many trips stop at the same stations, so
 * each sequence is stored once); the trips' times ({@link BrowserTripTimes}); where nobody may board and leave
 * ({@link EventAccess}); the day patterns ({@link DayPatterns.Columns}, with lengths in place of offsets); each trip's
 * day pattern in two bytes; each trip's {@link DataQuality#bits} (#259); the departures that are not regular
 * ({@link TimetableStore#isRegularDeparture}), each as the distance to the one before; the {@link ChangeTimes} (#422):
 * each station's minutes, its minutes of check-in and the departures with check-in, as the distances too; the
 * {@link FeedEnds} (#421): the first trip of each run of a feed's trips, and the epoch days the feeds end on.
 * <p>
 * The rare departures are shipped, not derived again, because they count days the file may leave out (#47): the server
 * works them out from every day of the feeds. Fewer than 3 in 100 are rare.
 * <p>
 * Left out, and why: trip IDs, route names, train numbers and translated names belong to journeys, which the server
 * builds (#11); the station name index stays on the server; the departures index is derived again on reading, as the
 * store does. Only the engine reads the file (engine/src/data_file.rs); the tests read it back in Java too. Times as
 * differences within a trip are small, repeating numbers, which cut the gzipped file of all of Europe to a fifth
 * (docs/HOSTING.md).
 */
final class BrowserDataFile {

    /** Bump on every change of the layout: a browser with another version searches on the server. */
    static final int FORMAT_VERSION = 13;

    private static final String ODBL_URL = "https://opendatacommons.org/licenses/odbl/1-0/";
    // What two bytes hold; the search engine takes no more either (EngineLimits)
    private static final int MAX_DAY_PATTERNS = 1 << Character.SIZE;
    private static final int COORDINATE_BYTES = Float.BYTES;
    // The file has no other input to hash: its own content hash is its version (BrowserDataStore)
    private static final byte[] NO_HASH = new byte[BinaryBlocks.HASH_BYTES];

    private BrowserDataFile() {
    }

    /**
     * Writes the file of one of the served graph's regions ({@link StoreRegion#of}), with the feeds of that region.
     * Every station of the store must be one of the graph's stations.
     */
    static void write(ServedGraph served, StoreRegion region, List<FeedTimespan> feeds, Path file)
            throws IOException {
        TimetableStore store = served.store();
        try (BinaryBlocks.Writer out = new BinaryBlocks.Writer(file, FORMAT_VERSION, NO_HASH)) {
            out.bytes(notice(region.name(), feeds).getBytes(StandardCharsets.UTF_8));
            writeStations(served, region, out);
            writeCities(served, region, out);
            int[] tripSequence = writeSequences(store, region, out);
            BrowserTripTimes.write(store, region.firstTrip(), tripSequence, out);
            EventAccess access = store.access().range(region.firstEvent(), region.eventCount());
            out.longs(access.noBoarding());
            out.longs(access.noAlighting());
            writeDayPatterns(store, region, out);
            out.bytes(tripQualities(store, region));
            out.bytes(rareDepartures(store, region));
            writeChangeTimes(store.changeTimes(), region, out);
            FeedEnds ends =
                    store.feedEnds().within(region.firstTrip(), region.firstTrip() + region.tripCount());
            out.bytes(VarInts.bytes(Arrays.stream(ends.firstTrip())));
            out.bytes(VarInts.bytes(Arrays.stream(ends.lastDay())));
        }
    }

    /** The region, the ODbL notice and each feed with the days it covers. */
    static String notice(String region, List<FeedTimespan> feeds) {
        StringBuilder text = new StringBuilder()
                .append("RailRadius rail timetable of the region ").append(region)
                .append(", derived from the GTFS feeds listed below.\n")
                .append("Made available under the Open Database License (ODbL) v1.0: ").append(ODBL_URL).append('\n')
                .append("Each source's publisher and licence: the Sources tab of the RailRadius About dialog.\n")
                .append("Feeds (source, first day, last day):\n");
        for (FeedTimespan feed : feeds) {
            text.append(feed.source()).append(' ').append(feed.validity().firstDay()).append(' ')
                    .append(feed.validity().lastDay()).append('\n');
        }
        return text.toString();
    }

    private static void writeStations(ServedGraph served, StoreRegion region, BinaryBlocks.Writer out)
            throws IOException {
        StationTable table = served.store().stations();
        List<String> ids = new ArrayList<>(region.stationCount());
        List<String> names = new ArrayList<>(region.stationCount());
        List<String> countries = new ArrayList<>(region.stationCount());
        int[] latitudeBits = new int[region.stationCount()];
        int[] longitudeBits = new int[region.stationCount()];
        for (int index = 0; index < region.stationCount(); index++) {
            String id = table.id(region.firstStation() + index);
            Station station = Objects.requireNonNull(served.station(id), id);
            ids.add(withoutZeroBytes(station.getId()));
            names.add(withoutZeroBytes(station.getName()));
            countries.add(withoutZeroBytes(station.getCountry()));
            latitudeBits[index] = coordinateBits(station.getLatitude());
            longitudeBits[index] = coordinateBits(station.getLongitude());
        }
        writeFrontCoded(ids, out);
        writeTexts(names, out);
        writeTexts(countries, out);
        out.bytes(lowestBytesFirst(latitudeBits));
        out.bytes(lowestBytesFirst(longitudeBits));
    }

    private static void writeCities(ServedGraph served, StoreRegion region, BinaryBlocks.Writer out)
            throws IOException {
        StationTable table = served.store().stations();
        List<City> cities = served.cities().all().stream()
                .filter(city -> StoreRegion.regionOf(city.place()).equals(region.name())).toList();
        writeTexts(cities.stream().map(City::id).toList(), out);
        out.bytes(VarInts.bytes(cities.stream().mapToInt(city -> city.stations().size())));
        out.bytes(VarInts.bytes(cities.stream().flatMap(city -> city.stations().stream())
                .mapToInt(station -> region.stationOf(table.indexOf(station.getId()).orElseThrow()))));
    }

    /** Each text as how many bytes it shares with the one before, then as the rest: IDs share their feed and more. */
    private static void writeFrontCoded(List<String> texts, BinaryBlocks.Writer out) throws IOException {
        VarInts.Writer shared = new VarInts.Writer();
        List<String> rests = new ArrayList<>(texts.size());
        byte[] before = {};
        for (String text : texts) {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            int mismatch = Arrays.mismatch(before, bytes);
            int length = mismatch < 0 ? bytes.length : mismatch;
            // Not up to inside a character
            while (length > 0 && length < bytes.length && (bytes[length] & 0xC0) == 0x80) length--;
            shared.add(length);
            rests.add(new String(bytes, length, bytes.length - length, StandardCharsets.UTF_8));
            before = bytes;
        }
        out.bytes(shared.toArray());
        writeTexts(rests, out);
    }

    /** The text, empty if missing. A zero byte would end it early in the file and shows nowhere: it is left out. */
    private static String withoutZeroBytes(String text) {
        return Objects.requireNonNullElse(text, "").replace("\0", "");
    }

    /** All the texts' UTF-8 bytes, each one ended by a zero byte. */
    private static void writeTexts(List<String> texts, BinaryBlocks.Writer out) throws IOException {
        StringBuilder all = new StringBuilder();
        for (String text : texts) all.append(text).append('\0');
        out.bytes(all.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** The lowest byte of every number, then every next one: neighbours' high bytes are alike. */
    private static byte[] lowestBytesFirst(int[] numbers) {
        byte[] bytes = new byte[numbers.length * COORDINATE_BYTES];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (numbers[i % numbers.length] >>> i / numbers.length * Byte.SIZE);
        }
        return bytes;
    }

    /**
     * Each stop's station by its place among the neighbours of the one before, which most are: those it was next to so
     * far, in the order met. Else their count plus the zigzag difference to the one before. The sequences run on, the
     * first stop after station 0.
     */
    private static byte[] stationCodes(int[] stations) {
        VarInts.Writer codes = new VarInts.Writer();
        Map<Integer, List<Integer>> neighbours = new HashMap<>();
        int before = 0;
        for (int station : stations) {
            List<Integer> known = neighbours.computeIfAbsent(before, first -> new ArrayList<>());
            int place = known.indexOf(station);
            if (place >= 0) {
                codes.add(place);
            } else {
                codes.add(known.size() + VarInts.zigzag(station - before));
                known.add(station);
                List<Integer> back = neighbours.computeIfAbsent(station, first -> new ArrayList<>());
                if (!back.contains(before)) back.add(before);
            }
            before = station;
        }
        return codes.toArray();
    }

    /** The day patterns the region's trips run on, each once, and each trip's. */
    private static void writeDayPatterns(TimetableStore store, StoreRegion region, BinaryBlocks.Writer out)
            throws IOException {
        DayPatterns.Builder patterns = new DayPatterns.Builder();
        int[] tripPatterns = new int[region.tripCount()];
        for (int trip = 0; trip < tripPatterns.length; trip++) {
            tripPatterns[trip] = patterns.intern(store.dayPatterns().days(store.dayPattern(region.firstTrip() + trip)));
        }
        DayPatterns.Columns columns = patterns.build().columns();
        int[] wordStart = columns.wordStart();
        if (wordStart.length - 1 > MAX_DAY_PATTERNS) {
            throw new IllegalStateException(wordStart.length - 1 + " day patterns, at most " + MAX_DAY_PATTERNS);
        }
        VarInts.Writer firstWords = new VarInts.Writer();
        for (int firstWord : columns.firstWords()) firstWords.add(VarInts.zigzag(firstWord));
        out.bytes(firstWords.toArray());
        out.bytes(VarInts.bytes(IntStream.range(1, wordStart.length).map(i -> wordStart[i] - wordStart[i - 1])));
        out.longs(columns.words());
        out.bytes(VarInts.bytes(Arrays.stream(columns.everyDayPatterns())));
        ByteBuffer twoBytes = ByteBuffer.allocate(tripPatterns.length * Character.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (int pattern : tripPatterns) twoBytes.putChar((char) pattern);
        out.bytes(twoBytes.array());
    }

    private static byte[] tripQualities(TimetableStore store, StoreRegion region) {
        byte[] qualities = new byte[region.tripCount()];
        for (int trip = 0; trip < qualities.length; trip++) {
            qualities[trip] = store.qualityBits(region.firstTrip() + trip);
        }
        return qualities;
    }

    private static void writeChangeTimes(ChangeTimes times, StoreRegion region, BinaryBlocks.Writer out)
            throws IOException {
        out.bytes(Arrays.copyOfRange(times.stationMinutes(), region.firstStation(), region.endStation()));
        out.bytes(Arrays.copyOfRange(times.checkInMinutes(), region.firstStation(), region.endStation()));
        out.bytes(distances(region, times::hasCheckIn));
    }

    /** The region's departures that are not regular, each as the distance to the one before, the first to event 0. */
    private static byte[] rareDepartures(TimetableStore store, StoreRegion region) {
        return distances(region, event -> store.departureSeconds(event) != TimetableStore.NO_LEG
                && !store.isRegularDeparture(event));
    }

    /** The region's events that the test holds for, by store event: each as the distance to the one before. */
    private static byte[] distances(StoreRegion region, IntPredicate holds) {
        VarInts.Writer distances = new VarInts.Writer();
        int before = 0;
        for (int event = 0; event < region.eventCount(); event++) {
            if (!holds.test(region.firstEvent() + event)) continue;
            distances.add(event - before);
            before = event;
        }
        return distances.toArray();
    }

    /**
     * Each distinct sequence of the region's stations once, numbered in the order trips first stop at it, and each
     * trip's, which it returns.
     */
    private static int[] writeSequences(TimetableStore store, StoreRegion region, BinaryBlocks.Writer out)
            throws IOException {
        Map<IntArrayKey, Integer> sequences = new HashMap<>();
        IntList stopCounts = new IntList();
        IntList stations = new IntList();
        int[] tripSequence = new int[region.tripCount()];
        for (int trip = 0; trip < tripSequence.length; trip++) {
            int firstEvent = store.firstEvent(region.firstTrip() + trip);
            int[] tripStations = new int[store.endEvent(region.firstTrip() + trip) - firstEvent];
            for (int stop = 0; stop < tripStations.length; stop++) {
                tripStations[stop] = region.stationOf(store.station(firstEvent + stop));
            }
            tripSequence[trip] = sequences.computeIfAbsent(new IntArrayKey(tripStations), sequence -> {
                stopCounts.add(tripStations.length);
                for (int station : tripStations) stations.add(station);
                return stopCounts.size() - 1;
            });
        }
        out.bytes(VarInts.bytes(Arrays.stream(stopCounts.toArray())));
        out.bytes(stationCodes(stations.toArray()));
        out.bytes(VarInts.newOrKnown(tripSequence));
        return tripSequence;
    }

    // Floats are exact to well under a metre at European latitudes, and halve the coordinates
    private static int coordinateBits(Double degrees) {
        return Float.floatToIntBits(degrees == null ? Float.NaN : degrees.floatValue());
    }
}

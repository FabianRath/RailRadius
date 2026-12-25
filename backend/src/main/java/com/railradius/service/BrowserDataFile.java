package com.railradius.service;

import com.railradius.model.Station;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.IntStream;

/**
 * The timetable of one region a browser searches on (#9, #258): a {@link BinaryBlocks} file with only what the search
 * and the map need. Its trips, events and stations are numbered from 0 within the region ({@link StoreRegion}): no trip
 * crosses two regions, so a search on it finds what the server's finds from the region's stations.
 * <p>
 * Blocks, nearly all of {@link VarInts}, as small numbers next to each other gzip best: the notice (UTF-8 text: the
 * region, ODbL and the feeds it comes from); the station IDs, names and countries, each as all their text and each
 * one's length (0 for a missing name or country); latitudes and longitudes as float bits (NaN if missing), the lowest
 * bytes of all first; the distinct stop sequences, as each one's stop count and their stations, each the difference to
 * the one before, and each trip's sequence (#48: many trips stop at the same stations, so each sequence is stored
 * once); the trips' times ({@link BrowserTripTimes}); where nobody may board and leave ({@link EventAccess}); the day
 * patterns ({@link DayPatterns.Columns}, with lengths in place of offsets); each trip's day pattern in two bytes; each
 * trip's {@link DataQuality#bits} (#259); the departures that are not regular
 * ({@link TimetableStore#isRegularDeparture}), each as the distance to the one before.
 * <p>
 * The rare departures are shipped, not derived again, because they count days the file may leave out (#47): the server
 * works them out from every day of the feeds. Fewer than 3 in 100 are rare.
 * <p>
 * Left out, and why: trip IDs, route names, train numbers and translated names belong to journeys, which the server
 * builds (#11); the station name index stays on the server; the departures index is derived again on reading, as the
 * store does. Times as differences within a trip are small, repeating numbers, which cut the gzipped file of all of
 * Europe to a fifth (docs/HOSTING.md).
 */
final class BrowserDataFile {

    /** Bump on every change of the layout: a browser with another version searches on the server. */
    static final int FORMAT_VERSION = 8;

    private static final String ODBL_URL = "https://opendatacommons.org/licenses/odbl/1-0/";
    // What two bytes hold; the search engine takes no more either (SearchLimits)
    private static final int MAX_DAY_PATTERNS = 1 << Character.SIZE;
    private static final int COORDINATE_BYTES = Float.BYTES;
    // The file has no other input to hash: its own content hash is its version (BrowserDataStore)
    private static final byte[] NO_HASH = new byte[BinaryBlocks.HASH_BYTES];

    private BrowserDataFile() {
    }

    /** What a browser reads: the stations by store index, the store, and the notice. */
    record BrowserData(List<Station> stations, TimetableStore store, String notice) {}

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
            writeSequences(store, region, out);
            BrowserTripTimes.write(store, region.firstTrip(), region.endTrip(), out);
            EventAccess access = store.access().range(region.firstEvent(), region.eventCount());
            out.longs(access.noBoarding());
            out.longs(access.noAlighting());
            writeDayPatterns(store, region, out);
            out.bytes(tripQualities(store, region));
            out.bytes(rareDepartures(store, region));
        }
    }

    static BrowserData read(Path file) throws IOException {
        try (BinaryBlocks.Reader in = new BinaryBlocks.Reader(file, FORMAT_VERSION)) {
            return read(in);
        }
    }

    /** Reads every block of the reader; the browser engine's reader reads the file from memory. */
    static BrowserData read(BinaryBlocks.Reader in) throws IOException {
        String notice = new String(in.bytes(), StandardCharsets.UTF_8);
        List<Station> stations = readStations(in);
        int[] sequenceStopCounts = VarInts.numbers(in.bytes());
        int[] sequenceStations = readDifferences(in.bytes());
        int[] tripSequence = VarInts.readNewOrKnown(in.bytes());
        int[] tripFirstEvent = tripFirstEvents(sequenceStopCounts, tripSequence);
        int[] evStation = eventStations(sequenceStopCounts, sequenceStations, tripSequence, tripFirstEvent);
        BrowserTripTimes.Times times = BrowserTripTimes.read(in, tripFirstEvent);
        EventAccess access = new EventAccess(in.longs(), in.longs());
        DayPatterns dayPatterns = readDayPatterns(in);
        int[] tripDayPattern = readTwoByteNumbers(in.bytes());
        byte[] tripQuality = in.bytes();
        long[] regularDeparture = regularDepartures(times.evDepSec(), in.bytes());
        in.checkAllRead();
        StationTable stationTable = StationTable.of(stations.stream().map(Station::getId).toList());
        TimetableStore store = TimetableStore.of(TimetableStoreBuilder.withoutTripNames(stationTable,
                tripFirstEvent, evStation, times.evDepSec(), times.evArrSec(), access, dayPatterns,
                tripDayPattern, tripQuality), regularDeparture);
        return new BrowserData(stations, store, notice);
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
            ids.add(station.getId());
            names.add(Objects.requireNonNullElse(station.getName(), ""));
            countries.add(Objects.requireNonNullElse(station.getCountry(), ""));
            latitudeBits[index] = coordinateBits(station.getLatitude());
            longitudeBits[index] = coordinateBits(station.getLongitude());
        }
        writeTexts(ids, out);
        writeTexts(names, out);
        writeTexts(countries, out);
        out.bytes(lowestBytesFirst(latitudeBits));
        out.bytes(lowestBytesFirst(longitudeBits));
    }

    private static List<Station> readStations(BinaryBlocks.Reader in) throws IOException {
        List<String> ids = readTexts(in);
        List<String> names = readTexts(in);
        List<String> countries = readTexts(in);
        int[] latitudeBits = readLowestBytesFirst(in.bytes());
        int[] longitudeBits = readLowestBytesFirst(in.bytes());
        List<Station> stations = new ArrayList<>(ids.size());
        for (int index = 0; index < ids.size(); index++) {
            stations.add(Station.builder()
                    .id(ids.get(index))
                    .name(emptyAsNull(names.get(index)))
                    .country(emptyAsNull(countries.get(index)))
                    .latitude(coordinate(latitudeBits[index]))
                    .longitude(coordinate(longitudeBits[index]))
                    .build());
        }
        return stations;
    }

    /** All the texts' UTF-8 bytes, then each one's length. */
    private static void writeTexts(List<String> texts, BinaryBlocks.Writer out) throws IOException {
        out.bytes(String.join("", texts).getBytes(StandardCharsets.UTF_8));
        out.bytes(VarInts.bytes(texts.stream().mapToInt(text -> text.getBytes(StandardCharsets.UTF_8).length)));
    }

    private static List<String> readTexts(BinaryBlocks.Reader in) throws IOException {
        byte[] all = in.bytes();
        List<String> texts = new ArrayList<>();
        int start = 0;
        for (int length : VarInts.numbers(in.bytes())) {
            texts.add(new String(all, start, length, StandardCharsets.UTF_8));
            start += length;
        }
        return texts;
    }

    /** The lowest byte of every number, then every next one: neighbours' high bytes are alike. */
    private static byte[] lowestBytesFirst(int[] numbers) {
        byte[] bytes = new byte[numbers.length * COORDINATE_BYTES];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (numbers[i % numbers.length] >>> i / numbers.length * Byte.SIZE);
        }
        return bytes;
    }

    private static int[] readLowestBytesFirst(byte[] bytes) {
        int[] numbers = new int[bytes.length / COORDINATE_BYTES];
        for (int i = 0; i < bytes.length; i++) {
            numbers[i % numbers.length] |= Byte.toUnsignedInt(bytes[i]) << i / numbers.length * Byte.SIZE;
        }
        return numbers;
    }

    /** Each number as the difference to the one before. */
    private static byte[] differences(int[] numbers) {
        VarInts.Writer codes = new VarInts.Writer();
        int before = 0;
        for (int number : numbers) {
            codes.add(VarInts.zigzag(number - before));
            before = number;
        }
        return codes.toArray();
    }

    private static int[] readDifferences(byte[] bytes) {
        int[] numbers = VarInts.numbers(bytes);
        int before = 0;
        for (int i = 0; i < numbers.length; i++) {
            before += VarInts.unzigzag(numbers[i]);
            numbers[i] = before;
        }
        return numbers;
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

    private static DayPatterns readDayPatterns(BinaryBlocks.Reader in) throws IOException {
        int[] firstWords = Arrays.stream(VarInts.numbers(in.bytes())).map(VarInts::unzigzag).toArray();
        int[] wordStart = new int[firstWords.length + 1];
        System.arraycopy(VarInts.numbers(in.bytes()), 0, wordStart, 1, firstWords.length);
        Arrays.parallelPrefix(wordStart, Integer::sum);
        return DayPatterns.of(new DayPatterns.Columns(firstWords, wordStart, in.longs(), VarInts.numbers(in.bytes())));
    }

    private static int[] readTwoByteNumbers(byte[] bytes) {
        ByteBuffer twoBytes = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        return IntStream.range(0, bytes.length / Character.BYTES).map(i -> twoBytes.getChar()).toArray();
    }

    private static byte[] tripQualities(TimetableStore store, StoreRegion region) {
        byte[] qualities = new byte[region.tripCount()];
        for (int trip = 0; trip < qualities.length; trip++) {
            qualities[trip] = store.qualityBits(region.firstTrip() + trip);
        }
        return qualities;
    }

    /** The region's departures that are not regular, each as the distance to the one before, the first to event 0. */
    private static byte[] rareDepartures(TimetableStore store, StoreRegion region) {
        VarInts.Writer distances = new VarInts.Writer();
        int before = 0;
        for (int event = 0; event < region.eventCount(); event++) {
            int storeEvent = region.firstEvent() + event;
            if (store.departureSeconds(storeEvent) == TimetableStore.NO_LEG) continue;
            if (store.isRegularDeparture(storeEvent)) continue;
            distances.add(event - before);
            before = event;
        }
        return distances.toArray();
    }

    /** Every event with a departure but the rare ones as a bit, as the store takes them. */
    private static long[] regularDepartures(int[] evDepSec, byte[] rareDistances) {
        BitSet regular = new BitSet(evDepSec.length);
        for (int event = 0; event < evDepSec.length; event++) {
            regular.set(event, evDepSec[event] != TimetableStore.NO_LEG);
        }
        int event = 0;
        for (int distance : VarInts.numbers(rareDistances)) {
            event += distance;
            regular.clear(event);
        }
        return Arrays.copyOf(regular.toLongArray(), (evDepSec.length + Long.SIZE - 1) / Long.SIZE);
    }

    /**
     * Each distinct sequence of the region's stations once, numbered in the order trips first stop at it, and each
     * trip's.
     */
    private static void writeSequences(TimetableStore store, StoreRegion region, BinaryBlocks.Writer out)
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
        out.bytes(differences(stations.toArray()));
        out.bytes(VarInts.newOrKnown(tripSequence));
    }

    private static int[] tripFirstEvents(int[] sequenceStopCounts, int[] tripSequence) {
        int[] firstEvents = new int[tripSequence.length + 1];
        for (int trip = 0; trip < tripSequence.length; trip++) {
            firstEvents[trip + 1] = firstEvents[trip] + sequenceStopCounts[tripSequence[trip]];
        }
        return firstEvents;
    }

    /** Each trip's sequence's stations, as its events' stations. */
    private static int[] eventStations(int[] sequenceStopCounts, int[] sequenceStations, int[] tripSequence,
                                       int[] tripFirstEvent) {
        int[] sequenceStart = new int[sequenceStopCounts.length + 1];
        for (int sequence = 0; sequence < sequenceStopCounts.length; sequence++) {
            sequenceStart[sequence + 1] = sequenceStart[sequence] + sequenceStopCounts[sequence];
        }
        int[] evStation = new int[tripFirstEvent[tripSequence.length]];
        for (int trip = 0; trip < tripSequence.length; trip++) {
            System.arraycopy(sequenceStations, sequenceStart[tripSequence[trip]], evStation, tripFirstEvent[trip],
                    sequenceStopCounts[tripSequence[trip]]);
        }
        return evStation;
    }

    // Floats are exact to well under a metre at European latitudes, and halve the coordinates
    private static int coordinateBits(Double degrees) {
        return Float.floatToIntBits(degrees == null ? Float.NaN : degrees.floatValue());
    }

    private static Double coordinate(int bits) {
        float degrees = Float.intBitsToFloat(bits);
        return Float.isNaN(degrees) ? null : (double) degrees;
    }

    private static String emptyAsNull(String value) {
        return value.isEmpty() ? null : value;
    }
}

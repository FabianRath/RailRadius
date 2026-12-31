package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.GtfsTime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Reads a file of {@link BrowserDataFile} back, so the tests can check that every value comes back and search it. The
 * server only writes the file; the engine reads it (engine/src/data_file.rs).
 */
final class BrowserDataReader {

    private static final int COORDINATE_BYTES = Float.BYTES;

    private BrowserDataReader() {
    }

    /**
     * What a browser reads: the stations by store index, the cities a search can start from (#423) with their stations
     * by index, the store, and the notice.
     */
    record BrowserData(List<Station> stations, Map<String, List<Integer>> cities, TimetableStore store,
                       String notice) {}

    static BrowserData read(Path file) throws IOException {
        try (BinaryBlocks.Reader in = new BinaryBlocks.Reader(file, BrowserDataFile.FORMAT_VERSION)) {
            return read(in);
        }
    }

    private static BrowserData read(BinaryBlocks.Reader in) throws IOException {
        String notice = new String(in.bytes(), StandardCharsets.UTF_8);
        List<Station> stations = readStations(in);
        Map<String, List<Integer>> cities = readCities(in);
        int[] sequenceStopCounts = VarIntReader.numbers(in.bytes());
        int[] sequenceStations = readStationCodes(in.bytes());
        int[] tripSequence = VarIntReader.readNewOrKnown(in.bytes());
        int[] tripFirstEvent = tripFirstEvents(sequenceStopCounts, tripSequence);
        int[] evStation = eventStations(sequenceStopCounts, sequenceStations, tripSequence, tripFirstEvent);
        Times times = readTimes(in, tripSequence, tripFirstEvent);
        EventAccess access = new EventAccess(in.longs(), in.longs());
        DayPatterns dayPatterns = readDayPatterns(in);
        int[] tripDayPattern = readTwoByteNumbers(in.bytes());
        byte[] tripQuality = in.bytes();
        long[] regularDeparture = regularDepartures(times.evDepSec(), in.bytes());
        ChangeTimes changeTimes = new ChangeTimes(in.bytes(), in.bytes(),
                events(times.evDepSec().length, in.bytes()));
        FeedEnds ends =
                new FeedEnds(VarIntReader.numbers(in.bytes()), VarIntReader.numbers(in.bytes()));
        in.checkAllRead();
        StationTable stationTable = StationTable.of(stations.stream().map(Station::getId).toList());
        TimetableStore store = TimetableStore.of(withoutTripNames(stationTable,
                tripFirstEvent, evStation, times.evDepSec(), times.evArrSec(), access, dayPatterns,
                tripDayPattern, tripQuality), regularDeparture, ends).withChangeTimes(changeTimes);
        return new BrowserData(stations, cities, store, notice);
    }

    private static List<Station> readStations(BinaryBlocks.Reader in) throws IOException {
        List<String> ids = readFrontCoded(in);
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

    private static Map<String, List<Integer>> readCities(BinaryBlocks.Reader in) throws IOException {
        List<String> ids = readTexts(in);
        int[] sizes = VarIntReader.numbers(in.bytes());
        Iterator<Integer> stations = Arrays.stream(VarIntReader.numbers(in.bytes())).iterator();
        Map<String, List<Integer>> cities = new HashMap<>();
        for (int city = 0; city < sizes.length; city++) {
            cities.put(ids.get(city), Stream.generate(stations::next).limit(sizes[city]).toList());
        }
        return cities;
    }

    private static List<String> readFrontCoded(BinaryBlocks.Reader in) throws IOException {
        int[] shared = VarIntReader.numbers(in.bytes());
        List<String> texts = readTexts(in);
        byte[] before = {};
        for (int i = 0; i < shared.length; i++) {
            String text = new String(before, 0, shared[i], StandardCharsets.UTF_8) + texts.get(i);
            texts.set(i, text);
            before = text.getBytes(StandardCharsets.UTF_8);
        }
        return texts;
    }

    private static List<String> readTexts(BinaryBlocks.Reader in) throws IOException {
        List<String> texts = new ArrayList<>(List.of(new String(in.bytes(), StandardCharsets.UTF_8).split("\0", -1)));
        // After the last text's zero byte
        texts.removeLast();
        return texts;
    }

    private static int[] readLowestBytesFirst(byte[] bytes) {
        int[] numbers = new int[bytes.length / COORDINATE_BYTES];
        for (int i = 0; i < bytes.length; i++) {
            numbers[i % numbers.length] |= Byte.toUnsignedInt(bytes[i]) << i / numbers.length * Byte.SIZE;
        }
        return numbers;
    }

    private static int[] readStationCodes(byte[] bytes) {
        int[] numbers = VarIntReader.numbers(bytes);
        Map<Integer, List<Integer>> neighbours = new HashMap<>();
        int before = 0;
        for (int i = 0; i < numbers.length; i++) {
            List<Integer> known = neighbours.computeIfAbsent(before, first -> new ArrayList<>());
            int code = numbers[i];
            int station = code < known.size() ? known.get(code) : before + VarIntReader.unzigzag(code - known.size());
            if (!known.contains(station)) known.add(station);
            List<Integer> back = neighbours.computeIfAbsent(station, first -> new ArrayList<>());
            if (!back.contains(before)) back.add(before);
            before = station;
            numbers[i] = station;
        }
        return numbers;
    }

    private static DayPatterns readDayPatterns(BinaryBlocks.Reader in) throws IOException {
        int[] firstWords = Arrays.stream(VarIntReader.numbers(in.bytes())).map(VarIntReader::unzigzag).toArray();
        int[] wordStart = new int[firstWords.length + 1];
        System.arraycopy(VarIntReader.numbers(in.bytes()), 0, wordStart, 1, firstWords.length);
        Arrays.parallelPrefix(wordStart, Integer::sum);
        return DayPatterns.of(
                new DayPatterns.Columns(firstWords, wordStart, in.longs(), VarIntReader.numbers(in.bytes())));
    }

    private static int[] readTwoByteNumbers(byte[] bytes) {
        ByteBuffer twoBytes = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        return IntStream.range(0, bytes.length / Character.BYTES).map(i -> twoBytes.getChar()).toArray();
    }

    /** A bit for each event given as the distance to the one before. */
    private static long[] events(int eventCount, byte[] distances) {
        BitSet events = new BitSet(eventCount);
        int event = 0;
        for (int distance : VarIntReader.numbers(distances)) {
            event += distance;
            events.set(event);
        }
        return Arrays.copyOf(events.toLongArray(), Math.ceilDiv(eventCount, Long.SIZE));
    }

    /** Every event with a departure but the rare ones as a bit, as the store takes them. */
    private static long[] regularDepartures(int[] evDepSec, byte[] rareDistances) {
        BitSet regular = new BitSet(evDepSec.length);
        for (int event = 0; event < evDepSec.length; event++) {
            regular.set(event, evDepSec[event] != TimetableStore.NO_LEG);
        }
        int event = 0;
        for (int distance : VarIntReader.numbers(rareDistances)) {
            event += distance;
            regular.clear(event);
        }
        return Arrays.copyOf(regular.toLongArray(), (evDepSec.length + Long.SIZE - 1) / Long.SIZE);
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

    private static Double coordinate(int bits) {
        float degrees = Float.intBitsToFloat(bits);
        return Float.isNaN(degrees) ? null : (double) degrees;
    }

    private static String emptyAsNull(String value) {
        return value.isEmpty() ? null : value;
    }

    /** Serves what was read, with no journeys by trip ID. */
    static void serve(TransitGraph graph, BrowserData data) {
        graph.serve(new BinaryCacheStore.BinaryCacheData(data.stations(), Map.of(), Map.of(), TripInfos.EMPTY,
                List.of(), data.store()));
    }

    /**
     * The parts of a store that can search but has no route names or trip IDs: the departures are derived from the
     * events.
     */
    static TimetableStore.Parts withoutTripNames(StationTable stations, int[] tripFirstEvent,
                                                 int[] evStation, int[] evDepSec, int[] evArrSec,
                                                 EventAccess access, DayPatterns dayPatterns,
                                                 int[] tripDayPattern, byte[] tripQuality) {
        int[] tripRouteName = new int[tripDayPattern.length];
        Arrays.fill(tripRouteName, TimetableStore.NO_ROUTE_NAME);
        TimetableStoreBuilder.Departures departures =
                TimetableStoreBuilder.departures(stations.size(), evStation, evDepSec);
        return new TimetableStore.Parts(stations, tripFirstEvent, evStation, evDepSec, evArrSec, access,
                dayPatterns, tripDayPattern, tripQuality, PackedStrings.of(List.of()), tripRouteName,
                PackedStrings.of(List.of()), departures.start(), departures.events());
    }

    /** Each event's arrival and departure seconds, as the store has them. */
    private record Times(int[] evArrSec, int[] evDepSec) {}

    /** The times of the trips whose events start at tripFirstEvent, as {@link BrowserTripTimes#write} wrote them. */
    private static Times readTimes(BinaryBlocks.Reader in, int[] tripSequence, int[] tripFirstEvent)
            throws IOException {
        ProtobufCursor profileDifferences = new ProtobufCursor(in.bytes());
        int[] tripProfile = readProfiles(in.bytes(), tripSequence);
        ProtobufCursor baseDifferences = new ProtobufCursor(in.bytes());
        List<int[]> profiles = new ArrayList<>();
        int[] evArrSec = new int[tripFirstEvent[tripProfile.length]];
        int[] evDepSec = new int[evArrSec.length];
        int base = 0;
        for (int trip = 0; trip < tripProfile.length; trip++) {
            int firstEvent = tripFirstEvent[trip];
            if (tripProfile[trip] == profiles.size()) {
                int[] differences = new int[2 * (tripFirstEvent[trip + 1] - firstEvent)];
                for (int i = 0; i < differences.length; i++) {
                    long code = profileDifferences.varint();
                    differences[i] = code == BrowserTripTimes.NO_TIME_CODE
                            ? BrowserTripTimes.NO_TIME : difference(code - 1);
                }
                profiles.add(differences);
            }
            int[] differences = profiles.get(tripProfile[trip]);
            base += difference(baseDifferences.varint());
            int previousSeconds = base;
            for (int event = firstEvent; event < tripFirstEvent[trip + 1]; event++) {
                int stop = event - firstEvent;
                evArrSec[event] = seconds(differences[2 * stop], previousSeconds);
                if (evArrSec[event] != TimetableStore.NO_LEG) previousSeconds = evArrSec[event];
                evDepSec[event] = seconds(differences[2 * stop + 1], previousSeconds);
                if (evDepSec[event] != TimetableStore.NO_LEG) previousSeconds = evDepSec[event];
            }
        }
        VarIntReader.checkAllRead(profileDifferences);
        VarIntReader.checkAllRead(baseDifferences);
        return new Times(evArrSec, evDepSec);
    }

    private static int[] readProfiles(byte[] codes, int[] tripSequence) {
        int[] profiles = VarIntReader.numbers(codes);
        Map<Integer, List<Integer>> recent = new HashMap<>();
        int next = 0;
        for (int trip = 0; trip < profiles.length; trip++) {
            List<Integer> last = recent.computeIfAbsent(tripSequence[trip], sequence -> new ArrayList<>());
            int code = profiles[trip];
            if (code == 0) {
                profiles[trip] = next++;
            } else if (code <= BrowserTripTimes.RECENT_PROFILES) {
                profiles[trip] = last.get(code - 1);
            } else {
                profiles[trip] = next + BrowserTripTimes.RECENT_PROFILES - code;
            }
            last.remove(Integer.valueOf(profiles[trip]));
            last.addFirst(profiles[trip]);
            if (last.size() > BrowserTripTimes.RECENT_PROFILES) last.removeLast();
        }
        return profiles;
    }

    private static int difference(long code) {
        int value = VarIntReader.unzigzag(code >>> 1);
        return (code & 1) == 0 ? value * GtfsTime.SECONDS_PER_MINUTE : value;
    }

    private static int seconds(int difference, int previousSeconds) {
        return difference == BrowserTripTimes.NO_TIME ? TimetableStore.NO_LEG : previousSeconds + difference;
    }
}

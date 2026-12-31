package com.railradius.service;

import com.railradius.dto.OperatorEnd;
import com.railradius.model.Station;
import com.railradius.service.BinaryCacheStore.BinaryCacheData;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The blocks of the store file ({@link BinaryCacheStore}). After a string table: stations (ID, name, parent station,
 * country, time zone, region as string indexes; latitude, longitude), translated names (stop, then its names as CSR),
 * the display names (station ID, name), the trip infos (train number, headsign, operator by store trip, then the
 * earlier headsigns of joined trains), the feed timespans (source, first and last day as epoch days, then the
 * early-ending operators as CSR: name and last day, and the trains per day as CSR), and the store
 * ({@link TimetableStore#writeTo}). A missing string is {@link StringTable#NONE}, a missing coordinate NaN.
 */
final class StoreLayout {

    /** Bump on every change of the layout or of how the store is built: a file with another version is not read. */
    static final int FORMAT_VERSION = 13;

    private StoreLayout() {
    }

    static void write(BinaryCacheData data, BinaryBlocks.Writer out) throws IOException {
        StringTable strings = new StringTable();
        int[][] stationColumns = stationColumns(data.stations(), strings);
        int[][] translatedNameColumns = translatedNameColumns(data.translatedNames(), strings);
        int[][] displayNameColumns = displayNameColumns(data.displayNames(), strings);
        int[][] tripInfoColumns = tripInfoColumns(data.tripInfos(), strings);
        int[][] feedColumns = feedColumns(data.feeds(), strings);
        strings.writeTo(out);
        out.intColumns(stationColumns);
        out.longs(data.stations().stream().mapToLong(station -> coordinateBits(station.getLatitude())).toArray());
        out.longs(data.stations().stream().mapToLong(station -> coordinateBits(station.getLongitude())).toArray());
        out.intColumns(translatedNameColumns);
        out.intColumns(displayNameColumns);
        out.intColumns(tripInfoColumns);
        out.intColumns(feedColumns);
        data.store().writeTo(out);
    }

    static BinaryCacheData read(BinaryBlocks.Reader in) throws IOException {
        String[] strings = StringTable.readFrom(in);
        return new BinaryCacheData(readStations(in, strings), readTranslatedNames(in, strings),
                readDisplayNames(in, strings), readTripInfos(in, strings), readFeeds(in, strings),
                TimetableStore.readFrom(in));
    }

    /** ID, name, parent station, country, time zone and region of each station. */
    private static int[][] stationColumns(List<Station> stations, StringTable strings) {
        int[][] columns = new int[6][stations.size()];
        for (int i = 0; i < stations.size(); i++) {
            Station station = stations.get(i);
            columns[0][i] = strings.index(station.getId());
            columns[1][i] = strings.index(station.getName());
            columns[2][i] = strings.index(station.getParentStation());
            columns[3][i] = strings.index(station.getCountry());
            columns[4][i] = strings.index(station.getTimeZone());
            columns[5][i] = strings.index(station.getRegion());
        }
        return columns;
    }

    static List<Station> readStations(BinaryBlocks.Reader in, String[] strings) throws IOException {
        int[] ids = in.ints();
        int[] names = in.ints();
        int[] parents = in.ints();
        int[] countries = in.ints();
        int[] timeZones = in.ints();
        int[] regions = in.ints();
        long[] latitudes = in.longs();
        long[] longitudes = in.longs();
        List<Station> stations = new ArrayList<>(ids.length);
        for (int i = 0; i < ids.length; i++) {
            stations.add(new Station(StringTable.at(strings, ids[i]), StringTable.at(strings, names[i]),
                    coordinate(latitudes[i]), coordinate(longitudes[i]), StringTable.at(strings, parents[i]),
                    StringTable.at(strings, countries[i]), StringTable.at(strings, timeZones[i]),
                    StringTable.at(strings, regions[i])));
        }
        return stations;
    }

    /** The stops, and their names as CSR. */
    private static int[][] translatedNameColumns(Map<String, Set<String>> translatedNames, StringTable strings) {
        int[] stops = new int[translatedNames.size()];
        int[] nameStart = new int[stops.length + 1];
        IntList names = new IntList();
        int stop = 0;
        for (Map.Entry<String, Set<String>> entry : translatedNames.entrySet()) {
            stops[stop] = strings.index(entry.getKey());
            entry.getValue().forEach(name -> names.add(strings.index(name)));
            nameStart[++stop] = names.size();
        }
        return new int[][] {stops, nameStart, names.toArray()};
    }

    private static Map<String, Set<String>> readTranslatedNames(BinaryBlocks.Reader in, String[] strings)
            throws IOException {
        int[] stops = in.ints();
        int[] nameStart = in.ints();
        int[] names = in.ints();
        Map<String, Set<String>> translatedNames = new HashMap<>(stops.length * 2);
        for (int stop = 0; stop < stops.length; stop++) {
            Set<String> stopNames = new HashSet<>();
            for (int i = nameStart[stop]; i < nameStart[stop + 1]; i++) {
                stopNames.add(strings[names[i]]);
            }
            translatedNames.put(strings[stops[stop]], stopNames);
        }
        return translatedNames;
    }

    /** Station ID and name. */
    private static int[][] displayNameColumns(Map<String, String> displayNames, StringTable strings) {
        int[][] columns = new int[2][displayNames.size()];
        int row = 0;
        for (Map.Entry<String, String> entry : displayNames.entrySet()) {
            columns[0][row] = strings.index(entry.getKey());
            columns[1][row++] = strings.index(entry.getValue());
        }
        return columns;
    }

    private static Map<String, String> readDisplayNames(BinaryBlocks.Reader in, String[] strings) throws IOException {
        int[] ids = in.ints();
        int[] names = in.ints();
        Map<String, String> displayNames = new HashMap<>(ids.length * 2);
        for (int row = 0; row < ids.length; row++) displayNames.put(strings[ids[row]], strings[names[row]]);
        return displayNames;
    }

    /**
     * Train number, headsign and operator of each store trip, then the earlier headsigns of joined trains: trip, end
     * and headsign.
     */
    private static int[][] tripInfoColumns(TripInfos tripInfos, StringTable strings) {
        int[][] columns = new int[6][tripInfos.size()];
        List<int[]> earlier = new ArrayList<>();
        for (int trip = 0; trip < tripInfos.size(); trip++) {
            TripInfo info = tripInfos.get(trip);
            columns[0][trip] = strings.index(info.trainNumber());
            columns[1][trip] = strings.index(info.headsign());
            columns[2][trip] = strings.index(info.operator());
            for (TripInfo.EarlierHeadsign part : info.earlier()) {
                earlier.add(new int[] {trip, part.endSeconds(), strings.index(part.headsign())});
            }
        }
        for (int column = 0; column < 3; column++) {
            int field = column;
            columns[3 + column] = earlier.stream().mapToInt(row -> row[field]).toArray();
        }
        return columns;
    }

    private static TripInfos readTripInfos(BinaryBlocks.Reader in, String[] strings) throws IOException {
        int[] trainNumbers = in.ints();
        int[] headsigns = in.ints();
        int[] operators = in.ints();
        int[] earlierTrips = in.ints();
        int[] earlierEnds = in.ints();
        int[] earlierHeadsigns = in.ints();
        Map<Integer, List<TripInfo.EarlierHeadsign>> earlier = new HashMap<>();
        for (int row = 0; row < earlierTrips.length; row++) {
            earlier.computeIfAbsent(earlierTrips[row], k -> new ArrayList<>())
                    .add(new TripInfo.EarlierHeadsign(earlierEnds[row], strings[earlierHeadsigns[row]]));
        }
        TripInfos tripInfos = new TripInfos(trainNumbers.length);
        for (int trip = 0; trip < trainNumbers.length; trip++) {
            tripInfos.set(trip, new TripInfo(StringTable.at(strings, trainNumbers[trip]),
                    StringTable.at(strings, headsigns[trip]), StringTable.at(strings, operators[trip]),
                    earlier.getOrDefault(trip, List.of())));
        }
        return tripInfos;
    }

    /**
     * Source, first and last day of each feed, then its early-ending operators (name, last day) and its trains
     * per day, both as CSR.
     */
    private static int[][] feedColumns(List<FeedTimespan> feeds, StringTable strings) {
        int[] sources = new int[feeds.size()];
        int[] firstDays = new int[feeds.size()];
        int[] lastDays = new int[feeds.size()];
        int[] operatorStart = new int[feeds.size() + 1];
        IntList operators = new IntList();
        IntList operatorLastDays = new IntList();
        int[] trainStart = new int[feeds.size() + 1];
        IntList trainsPerDay = new IntList();
        for (int feed = 0; feed < feeds.size(); feed++) {
            FeedTimespan timespan = feeds.get(feed);
            sources[feed] = strings.index(timespan.source());
            firstDays[feed] = Math.toIntExact(timespan.validity().firstDay().toEpochDay());
            lastDays[feed] = Math.toIntExact(timespan.validity().lastDay().toEpochDay());
            for (OperatorEnd end : timespan.earlyEndingOperators()) {
                operators.add(strings.index(end.getOperator()));
                operatorLastDays.add(Math.toIntExact(end.getLastServiceDate().toEpochDay()));
            }
            operatorStart[feed + 1] = operators.size();
            timespan.trainsPerDay().forEach(trainsPerDay::add);
            trainStart[feed + 1] = trainsPerDay.size();
        }
        return new int[][] {sources, firstDays, lastDays, operatorStart, operators.toArray(),
                operatorLastDays.toArray(), trainStart, trainsPerDay.toArray()};
    }

    private static List<FeedTimespan> readFeeds(BinaryBlocks.Reader in, String[] strings) throws IOException {
        int[] sources = in.ints();
        int[] firstDays = in.ints();
        int[] lastDays = in.ints();
        int[] operatorStart = in.ints();
        int[] operators = in.ints();
        int[] operatorLastDays = in.ints();
        int[] trainStart = in.ints();
        int[] trainsPerDay = in.ints();
        List<FeedTimespan> feeds = new ArrayList<>(sources.length);
        for (int feed = 0; feed < sources.length; feed++) {
            List<OperatorEnd> earlyEnding = new ArrayList<>();
            for (int i = operatorStart[feed]; i < operatorStart[feed + 1]; i++) {
                earlyEnding.add(new OperatorEnd(strings[operators[i]], LocalDate.ofEpochDay(operatorLastDays[i])));
            }
            FeedValidity validity = new FeedValidity(LocalDate.ofEpochDay(firstDays[feed]),
                    LocalDate.ofEpochDay(lastDays[feed]));
            List<Integer> trains =
                    Arrays.stream(trainsPerDay, trainStart[feed], trainStart[feed + 1]).boxed().toList();
            feeds.add(new FeedTimespan(strings[sources[feed]], validity, List.copyOf(earlyEnding), trains));
        }
        return feeds;
    }

    private static long coordinateBits(Double degrees) {
        return Double.doubleToLongBits(degrees != null ? degrees : Double.NaN);
    }

    private static Double coordinate(long bits) {
        double degrees = Double.longBitsToDouble(bits);
        return Double.isNaN(degrees) ? null : degrees;
    }
}

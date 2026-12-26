package com.railradius.service;

import com.railradius.dto.OperatorEnd;
import com.railradius.model.Station;
import com.railradius.util.ContentVersion;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Reads and writes what the app serves as one {@link BinaryBlocks} file (S20): stations, their translated names, the
 * {@link TripInfo} of each store trip, how long each feed runs ({@link FeedTimespan}, F29) and the
 * {@link TimetableStore}. Reading it takes well under a second, where
 * parsing the zips takes minutes. The dev machine writes it after each load of the zips; its hash is that of the zips
 * it was built from, so a server's file can be traced to them.
 * <p>
 * After a string table, the blocks are: stations (ID, name, parent station, country, time zone, region as string
 * indexes; latitude, longitude), translated names (stop, then its names as CSR), the display names (station ID, name),
 * the trip infos (train number, headsign, operator by store trip, then the earlier headsigns of joined trains), the
 * feed timespans (source, first and last day as epoch days, then the early-ending operators as CSR: name and last day,
 * and the trains per day as CSR), and the store ({@link TimetableStore#writeTo}). A missing string is
 * {@link #NO_STRING}, a missing coordinate NaN.
 */
@Component
@Slf4j
public class BinaryCacheStore {

    /** Bump on every change of the layout or of how the store is built: a file with another version is not read. */
    static final int FORMAT_VERSION = 11;

    private static final int NO_STRING = -1;
    private static final long BYTES_PER_MB = 1024 * 1024;
    private static final String PART_SUFFIX = ".part";
    // Large, so a hard disk that also feeds the parsing seeks less
    private static final int HASH_CHUNK_BYTES = 1 << 20;
    private static final String HASH_ALGORITHM = "SHA-256";

    private final Path file;

    BinaryCacheStore(@Value("${railradius.gtfs.store-file:data/gtfs-store.bin}") String storeFile) {
        this.file = Path.of(storeFile).toAbsolutePath();
    }

    /**
     * What the file holds. tripInfos.get(i) belongs to the store's trip i; feeds are sorted by source. The stations
     * have their feeds' names, by which stops are matched; {@code displayNames} holds, by station ID, the name to show
     * where it is another one ({@link StationDisplayNames}).
     */
    record BinaryCacheData(List<Station> stations, Map<String, Set<String>> translatedNames,
                           Map<String, String> displayNames, TripInfos tripInfos, List<FeedTimespan> feeds,
                           TimetableStore store) {

        BinaryCacheData withDisplayNames(Map<String, String> names) {
            return new BinaryCacheData(stations, translatedNames, names, tripInfos, feeds, store);
        }
    }

    /** Strings by index, each stored once. */
    private static final class StringTable {

        private final Map<String, Integer> indexes = new HashMap<>();
        private final List<String> strings = new ArrayList<>();

        int index(String value) {
            if (value == null) return NO_STRING;
            return indexes.computeIfAbsent(value, k -> {
                strings.add(k);
                return strings.size() - 1;
            });
        }
    }

    /** Empty if the file is missing, and with a WARN if it has another format version or can't be read. */
    Optional<BinaryCacheData> load() {
        if (!Files.exists(file)) {
            log.info("No binary cache file at {}", file);
            return Optional.empty();
        }
        long startMs = System.currentTimeMillis();
        try (BinaryBlocks.Reader in = new BinaryBlocks.Reader(file, FORMAT_VERSION)) {
            BinaryCacheData data = read(in);
            in.checkAllRead();
            log.info("Binary cache read in {} ms ({} MB, built from the zips with {} {})",
                    System.currentTimeMillis() - startMs, Files.size(file) / BYTES_PER_MB, HASH_ALGORITHM,
                    HexFormat.of().formatHex(in.hash()));
            BuildInfo.log(file, in.hash());
            BuildInfo.checkTimeZones(file);
            return Optional.of(data);
        } catch (Exception e) {
            log.warn("Binary cache {} is not usable", file, e);
            return Optional.empty();
        }
    }

    /**
     * Writes the data with the hash of inputFiles, the zips it comes from (in this order). Logs a failure. The file
     * takes the place of the one before only after {@code check}, which throws if the data must not be used.
     */
    void save(BinaryCacheData data, List<Path> inputFiles, ZipsHash zipsHash, Runnable check) {
        Path part = file.resolveSibling(file.getFileName() + PART_SUFFIX);
        long startMs = System.currentTimeMillis();
        Optional<byte[]> hash = writePart(data, inputFiles, zipsHash, part);
        try {
            check.run();
        } catch (RuntimeException | Error e) {
            delete(part);
            throw e;
        }
        if (hash.isEmpty()) return;
        try {
            // A server never sees a half-written file
            Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            BuildInfo.write(file, hash.get(), inputFiles);
            log.info("Binary cache saved to {} in {} ms ({} MB)", file, System.currentTimeMillis() - startMs,
                    Files.size(file) / BYTES_PER_MB);
        } catch (Exception e) {
            log.error("Failed to save the binary cache to {}", file, e);
        }
    }

    /** Returns the hash in the file's header; empty if the file could not be written, which is logged. */
    private Optional<byte[]> writePart(BinaryCacheData data, List<Path> inputFiles, ZipsHash zipsHash, Path part) {
        try {
            Files.createDirectories(file.getParent());
            byte[] hash = zipsHash.of(inputFiles);
            try (BinaryBlocks.Writer out = new BinaryBlocks.Writer(part, FORMAT_VERSION, hash)) {
                write(data, out);
            }
            return Optional.of(hash);
        } catch (Exception e) {
            log.error("Failed to write the binary cache {}", part, e);
            return Optional.empty();
        }
    }

    void delete() {
        if (delete(file)) log.info("Binary cache deleted");
        delete(BuildInfo.fileOf(file));
    }

    private static boolean delete(Path path) {
        try {
            return Files.deleteIfExists(path);
        } catch (IOException e) {
            log.error("Failed to delete {}", path, e);
            return false;
        }
    }

    String path() {
        return file.toString();
    }

    boolean exists() {
        return Files.exists(file);
    }

    /** 0 if the file is missing. */
    long sizeMb() {
        return file.toFile().length() / BYTES_PER_MB;
    }

    private static void write(BinaryCacheData data, BinaryBlocks.Writer out) throws IOException {
        StringTable strings = new StringTable();
        int[][] stationColumns = stationColumns(data.stations(), strings);
        int[][] translatedNameColumns = translatedNameColumns(data.translatedNames(), strings);
        int[][] displayNameColumns = displayNameColumns(data.displayNames(), strings);
        int[][] tripInfoColumns = tripInfoColumns(data.tripInfos(), strings);
        int[][] feedColumns = feedColumns(data.feeds(), strings);
        PackedStrings.of(strings.strings).writeTo(out);
        for (int[] column : stationColumns) {
            out.ints(column);
        }
        out.longs(data.stations().stream().mapToLong(station -> coordinateBits(station.getLatitude())).toArray());
        out.longs(data.stations().stream().mapToLong(station -> coordinateBits(station.getLongitude())).toArray());
        for (int[] column : translatedNameColumns) {
            out.ints(column);
        }
        for (int[] column : displayNameColumns) {
            out.ints(column);
        }
        for (int[] column : tripInfoColumns) {
            out.ints(column);
        }
        for (int[] column : feedColumns) {
            out.ints(column);
        }
        data.store().writeTo(out);
    }

    /** Only the stations of a store file, for a build tool that needs no timetable (#247). */
    static List<Station> readStations(Path file) throws IOException {
        try (BinaryBlocks.Reader in = new BinaryBlocks.Reader(file, FORMAT_VERSION)) {
            return readStations(in, readStrings(in));
        }
    }

    private static BinaryCacheData read(BinaryBlocks.Reader in) throws IOException {
        String[] strings = readStrings(in);
        return new BinaryCacheData(readStations(in, strings), readTranslatedNames(in, strings),
                readDisplayNames(in, strings), readTripInfos(in, strings), readFeeds(in, strings),
                TimetableStore.readFrom(in));
    }

    private static String[] readStrings(BinaryBlocks.Reader in) throws IOException {
        PackedStrings packed = PackedStrings.readFrom(in);
        // Decoded once, so equal strings share one instance, like the graph's station IDs (S16)
        String[] strings = new String[packed.size()];
        for (int i = 0; i < strings.length; i++) {
            strings[i] = packed.get(i);
        }
        return strings;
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

    private static List<Station> readStations(BinaryBlocks.Reader in, String[] strings) throws IOException {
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
            stations.add(new Station(string(strings, ids[i]), string(strings, names[i]), coordinate(latitudes[i]),
                    coordinate(longitudes[i]), string(strings, parents[i]), string(strings, countries[i]),
                    string(strings, timeZones[i]), string(strings, regions[i])));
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
            tripInfos.set(trip, new TripInfo(string(strings, trainNumbers[trip]), string(strings, headsigns[trip]),
                    string(strings, operators[trip]), earlier.getOrDefault(trip, List.of())));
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

    private static String string(String[] strings, int index) {
        return index == NO_STRING ? null : strings[index];
    }

    private static long coordinateBits(Double degrees) {
        return Double.doubleToLongBits(degrees != null ? degrees : Double.NaN);
    }

    private static Double coordinate(long bits) {
        double degrees = Double.longBitsToDouble(bits);
        return Double.isNaN(degrees) ? null : degrees;
    }

    /** What a store's header names the zips by that it was built from; they are in file name order. */
    static byte[] hash(List<Path> inputFiles) throws IOException {
        MessageDigest digest = ContentVersion.digest();
        byte[] chunk = new byte[HASH_CHUNK_BYTES];
        for (Path inputFile : inputFiles) {
            try (InputStream in = Files.newInputStream(inputFile)) {
                for (int read = in.read(chunk); read > 0; read = in.read(chunk)) digest.update(chunk, 0, read);
            }
        }
        return digest.digest();
    }
}

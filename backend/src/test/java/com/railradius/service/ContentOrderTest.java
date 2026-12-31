package com.railradius.service;

import com.railradius.model.Station;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.function.BinaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class ContentOrderTest {

    // A store file begins with its magic, its format version and the hash of the zips, which differs with their bytes
    private static final int HEADER_BYTES = 2 * Integer.BYTES + BinaryBlocks.HASH_BYTES;
    private static final List<String> SHUFFLED_FILES = List.of("stops.txt", "trips.txt", "stop_times.txt");
    private static final List<String> TRIP_ID_COLUMNS = List.of("trip_id", "from_trip_id", "to_trip_id");

    @TempDir
    Path tempDir;

    static List<List<String>> feedCombinations() {
        return SearchSnapshotTest.feedCombinations();
    }

    @ParameterizedTest
    @MethodSource("feedCombinations")
    void shuffledStopsAndTripsGiveTheSameStore(List<String> feeds) throws IOException {
        Random random = new Random(1);
        GtfsTestFixtures.load(tempDir.resolve("as-published"), feeds.toArray(String[]::new));
        loadEdited(tempDir.resolve("shuffled"), feeds, (file, text) ->
                SHUFFLED_FILES.contains(file) ? shuffled(text, random) : text);

        assertThat(storeBytes(tempDir.resolve("shuffled"))).isEqualTo(storeBytes(tempDir.resolve("as-published")));
    }

    // The store holds the trip IDs, the browser's file does not: there a feed's new IDs change nothing
    @ParameterizedTest
    @MethodSource("feedCombinations")
    void newTripIdsGiveTheSameBrowserFile(List<String> feeds) throws IOException {
        ServedGraph published = GtfsTestFixtures.load(tempDir.resolve("as-published"), feeds.toArray(String[]::new))
                .served();
        ServedGraph renamed = loadEdited(tempDir.resolve("renamed"), feeds,
                ContentOrderTest::withNewTripIds).served();

        List<StoreRegion> regions = StoreRegion.of(published);
        assertThat(StoreRegion.of(renamed)).isEqualTo(regions);
        for (StoreRegion region : regions) {
            assertThat(browserFile(renamed, region, "renamed")).as(region.name())
                    .isEqualTo(browserFile(published, region, "as-published"));
        }
    }

    // What the engine's side must be able to do (ContentOrder): check the order with what a region's file holds
    @ParameterizedTest
    @MethodSource("feedCombinations")
    void aBrowserFileIsInTheOrderItsOwnValuesGive(List<String> feeds) throws IOException {
        ServedGraph served = GtfsTestFixtures.load(tempDir, feeds.toArray(String[]::new)).served();

        for (StoreRegion region : StoreRegion.of(served)) {
            Path file = tempDir.resolve(region.name() + ".bin");
            BrowserDataFileTest.write(served, region, file);
            BrowserDataReader.BrowserData read = BrowserDataReader.read(file);
            assertThat(read.stations()).extracting(station -> utf8(station)).isSortedAccordingTo(Arrays::compareUnsigned);
            TimetableStore store = read.store();
            for (int trip = 1; trip < store.tripCount(); trip++) {
                assertThat(Arrays.compare(key(store, trip - 1), key(store, trip))).as("trip %d", trip).isNegative();
            }
        }
    }

    private static byte[] utf8(Station station) {
        return station.getId().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * The trip's place in the order as numbers: stations, a lower number where they end, times, quality, who may not
     * board and leave, and for each day of two years whether it does not run.
     */
    private static int[] key(TimetableStore store, int trip) {
        int[] events = IntStream.range(store.firstEvent(trip), store.endEvent(trip)).toArray();
        ServiceDays days = store.dayPatterns().days(store.dayPattern(trip));
        int firstDay = (int) GtfsTestFixtures.TODAY.toEpochDay() - PastDays.MAX_KEPT;
        return Stream.of(
                        Arrays.stream(events).map(store::station),
                        IntStream.of(-1),
                        Arrays.stream(events).flatMap(event ->
                                IntStream.of(store.arrivalSeconds(event), store.departureSeconds(event))),
                        IntStream.of(Byte.toUnsignedInt(store.qualityBits(trip))),
                        Arrays.stream(events).map(event -> store.access().mayBoard(event) ? 0 : 1),
                        Arrays.stream(events).map(event -> store.access().mayAlight(event) ? 0 : 1),
                        IntStream.range(firstDay, firstDay + 2 * 366)
                                .map(day -> days == ServiceDays.EVERY_DAY || days.dayCountWithin(day, 1) == 1 ? 0 : 1))
                .flatMapToInt(numbers -> numbers).toArray();
    }

    private static TransitGraph loadEdited(Path dir, List<String> feeds, BinaryOperator<String> edit)
            throws IOException {
        Path gtfsDir = Files.createDirectories(dir.resolve("gtfs"));
        for (String feed : feeds) {
            Files.move(GtfsTestFixtures.editedZip(dir, feed, edit),
                    gtfsDir.resolve("gtfs_" + feed.split("-")[0] + ".zip"));
        }
        // No folders: the data service loads the zips already in dir/gtfs
        return GtfsTestFixtures.load(dir);
    }

    private static byte[] storeBytes(Path dir) throws IOException {
        byte[] bytes = Files.readAllBytes(dir.resolve("gtfs-store.bin"));
        return Arrays.copyOfRange(bytes, HEADER_BYTES, bytes.length);
    }

    private byte[] browserFile(ServedGraph served, StoreRegion region, String name) throws IOException {
        Path file = tempDir.resolve(name + "-" + region.name() + ".bin");
        BrowserDataFileTest.write(served, region, file);
        return Files.readAllBytes(file);
    }

    /** The file's lines after its header in another order. */
    private static String shuffled(String text, Random random) {
        List<String> lines = new ArrayList<>(text.lines().toList());
        Collections.shuffle(lines.subList(1, lines.size()), random);
        return String.join("\n", lines) + "\n";
    }

    /** The file with every trip ID turned round ("QT1" as "1TQ"), which puts a feed's trips in another ID order. */
    private static String withNewTripIds(String file, String text) {
        List<String> lines = text.lines().toList();
        List<String> header = Arrays.asList(lines.getFirst().replace("\uFEFF", "").split(","));
        int[] columns = IntStream.range(0, header.size()).filter(column -> TRIP_ID_COLUMNS.contains(header.get(column)))
                .toArray();
        if (columns.length == 0) return text;
        return lines.stream().skip(1).map(line -> {
            String[] fields = line.split(",", -1);
            for (int column : columns) fields[column] = new StringBuilder(fields[column]).reverse().toString();
            return String.join(",", fields);
        }).collect(Collectors.joining("\n", lines.getFirst() + "\n", "\n"));
    }
}

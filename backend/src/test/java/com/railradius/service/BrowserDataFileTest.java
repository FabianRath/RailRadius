package com.railradius.service;

import com.railradius.model.Station;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.offset;
import static org.assertj.core.api.Assertions.tuple;

class BrowserDataFileTest {

    // Coordinates travel as floats, and the quick file moves them to a grid of 2^-16 degrees
    private static final double COORDINATE_TOLERANCE_DEG = 2e-5;
    // The blocks of the file: those of the stations' places, those of 8-byte words and how many there are
    private static final Set<Integer> PLACE_BLOCKS = Set.of(5, 6);
    private static final Set<Integer> WORD_BLOCKS = Set.of(16, 17, 20);
    private static final int BLOCKS = 30;
    // Relative to backend/, where Maven runs the tests; the browser engine's build check reads it (scripts/engine.sh)
    private static final Path ENGINE_CHECK_DIR = Path.of("target/browser-engine-check");
    // The searches the engine checks, each in a mode and over a horizon, and the infix of their files: the
    // theoretical network's (#280) are named <combination>.<region>.theoretical..., the whole timetable's (#274) .all
    private static final List<CheckedSearch> CHECKED_SEARCHES = List.of(
            new CheckedSearch(NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS, ""),
            new CheckedSearch(NetworkMode.THEORETICAL, SearchHorizon.FOUR_WEEKS, ".theoretical"),
            new CheckedSearch(NetworkMode.LIVE, SearchHorizon.WHOLE_TIMETABLE, ".all"));

    private record CheckedSearch(NetworkMode mode, SearchHorizon horizon, String infix) {}
    // A store-positions dump line: station, transfers, minutes, then the rides as "trip board alight | ..."
    private static final String FIELD_SEPARATOR = "\t";
    private static final String RIDE_SEPARATOR = " \\| ";
    private static final int POSITIONS_FIELD = 3;

    @TempDir
    Path tempDir;

    static List<List<String>> feedCombinations() {
        return SearchSnapshotTest.feedCombinations();
    }

    @ParameterizedTest
    @MethodSource("feedCombinations")
    void aReadBackStoreHasEverythingTheSearchReads(List<String> feeds) throws IOException {
        ServedGraph served = GtfsTestFixtures.load(tempDir, feeds.toArray(String[]::new)).served();

        BrowserDataReader.BrowserData read = writeAndRead(served);

        assertThat(searchView(read.store())).containsExactlyElementsOf(searchView(served.store()));
    }

    // Files of an earlier format or combination would fail the engine's check
    @BeforeAll
    static void emptyTheEngineCheckDirectory() throws IOException {
        if (!Files.isDirectory(ENGINE_CHECK_DIR)) return;
        try (Stream<Path> files = Files.list(ENGINE_CHECK_DIR)) {
            for (Path file : files.toList()) {
                Files.delete(file);
            }
        }
    }

    /**
     * Per region (#258), searches from each of the region's stations, live and theoretical (#280), and live over the
     * whole timetable (#274; the network reach is searched on the server only, #281). Strict: the same
     * rides at the same store positions as the server, counted within the region. Same result: what the server finds
     * (#32). Each region's file and per mode its strict results are also left in {@link #ENGINE_CHECK_DIR}: the browser
     * engine's build check searches the same file in WebAssembly and must show the same (#10).
     */
    @ParameterizedTest
    @MethodSource("feedCombinations")
    void searchingEachRegionsFileFindsWhatTheServerFinds(List<String> feeds) throws IOException {
        TransitGraph server = GtfsTestFixtures.loadWithWorldBorders(tempDir, feeds.toArray(String[]::new));
        String combination = String.join("+", feeds);

        for (StoreRegion region : StoreRegion.of(server.served())) {
            Path file = tempDir.resolve(region.name() + ".bin");
            write(server.served(), region, file);
            Path unpacked = packAndUnpack(file);
            assertSameButForPlaces(unpacked, file);
            // Also the engine's order of content is the server's: the unpacker numbers stations and trips itself (#486)
            assertThat(packSmallAndUnpack(file)).hasSameBinaryContentAs(unpacked);
            TransitGraph browser = TransitGraph.withToday(GtfsTestFixtures.TODAY);
            BrowserDataReader.serve(browser, BrowserDataReader.read(unpacked));
            String name = combination + "." + region.name();
            Files.createDirectories(ENGINE_CHECK_DIR);
            Files.copy(packedPath(file), ENGINE_CHECK_DIR.resolve(name + ".bin"), StandardCopyOption.REPLACE_EXISTING);
            // For the unpacker in WebAssembly, which must make the same file of the packed one (#486)
            Files.copy(file.resolveSibling(file.getFileName() + ".pack"), ENGINE_CHECK_DIR.resolve(name + ".pack"),
                    StandardCopyOption.REPLACE_EXISTING);
            Files.copy(unpacked, ENGINE_CHECK_DIR.resolve(name + ".unpacked"), StandardCopyOption.REPLACE_EXISTING);
            for (CheckedSearch checked : CHECKED_SEARCHES) {
                checkAndLeaveForTheEngine(server, browser, region, checked, name + checked.infix());
            }
        }
    }

    /** For the engine's build check, which applies an update in WebAssembly as the page does (#486). */
    @Test
    void anUpdateBetweenTwoVersionsIsLeftForTheEngine() throws IOException {
        NativeEngine engine = GtfsTestFixtures.nativeEngine();
        List<Path> versions = new ArrayList<>();
        for (String[] feeds : new String[][] {{"alpha"}, {"alpha", "beta"}}) {
            TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve("v" + versions.size()), feeds);
            Path file = tempDir.resolve(versions.size() + ".bin");
            write(graph.served(), StoreRegion.of(graph.served()).getFirst(), file);
            versions.add(packAndUnpack(file));
        }
        Path update = tempDir.resolve("changes.update");

        engine.update(versions.get(0), versions.get(1), (int) GtfsTestFixtures.TODAY.toEpochDay(), update);

        Files.createDirectories(ENGINE_CHECK_DIR);
        Files.copy(versions.get(0), ENGINE_CHECK_DIR.resolve("update.older"), StandardCopyOption.REPLACE_EXISTING);
        Files.copy(versions.get(1), ENGINE_CHECK_DIR.resolve("update.newer"), StandardCopyOption.REPLACE_EXISTING);
        Files.copy(update, ENGINE_CHECK_DIR.resolve("update.changes"), StandardCopyOption.REPLACE_EXISTING);
    }

    private static void checkAndLeaveForTheEngine(TransitGraph server, TransitGraph browser, StoreRegion region,
                                                  CheckedSearch checked, String name) throws IOException {
        List<String> starts = startIds(server.served(), region);
        NetworkMode mode = checked.mode();
        SearchHorizon horizon = checked.horizon();
        String strict = inRegion(SearchSnapshotTest.dump(server, SearchSnapshot.RideFormat.STORE_POSITIONS, mode,
                horizon, starts), region);
        String sameResult = SearchSnapshotTest.dump(server, SearchSnapshot.RideFormat.STATIONS_AND_TIMES, mode,
                horizon, starts);

        assertThat(SearchSnapshotTest.dump(browser, SearchSnapshot.RideFormat.STORE_POSITIONS, mode, horizon))
                .as(name).isEqualTo(strict);
        assertThat(SearchSnapshotTest.dump(browser, SearchSnapshot.RideFormat.STATIONS_AND_TIMES, mode, horizon))
                .as(name).isEqualTo(sameResult);
        Files.writeString(ENGINE_CHECK_DIR.resolve(name + ".txt"), strict);
    }

    // The mini feeds have no calendar, so no days to list: the graph gets made-up ones. Nothing of "merged" is left
    // in the store, as if a feed's stations and trips had all been merged into another feed's
    @Test
    void eachRegionsFileHoldsOnlyItsStationsAndFeeds() throws IOException {
        ServedGraph loaded = GtfsTestFixtures.loadWithWorldBorders(tempDir, "alpha", "beta", "testamerica").served();
        LocalDate day = LocalDate.of(2026, 1, 1);
        ServedGraph served = new ServedGraph(loaded.stations(), loaded.tripInfos(), loaded.store(),
                List.of(feed("alpha", day, day), feed("beta", day, day), feed("merged", day, day),
                        feed("testamerica", day, day)), loaded.searchIndex(),
                LineNetwork.timetabled(loaded.store()), Cities.NONE);
        List<StoreRegion> regions = StoreRegion.of(served);
        assertThat(regions).extracting(StoreRegion::name).containsExactly("europe", "north-america");

        for (StoreRegion region : regions) {
            Path file = tempDir.resolve(region.name() + ".bin");
            write(served, region, file);
            BrowserDataReader.BrowserData read = BrowserDataReader.read(file);

            assertThat(read.stations()).extracting(Station::getId)
                    .containsExactlyInAnyOrderElementsOf(stationIds(served, region));
            assertThat(read.store().tripCount()).isEqualTo(region.tripCount());
            assertThat(read.notice()).contains("region " + region.name());
        }
        assertThat(StoreRegion.feedsByRegion(served, regions).get(regions.getFirst())).extracting(FeedTimespan::source)
                .containsExactly("alpha", "beta", "merged");
        assertThat(StoreRegion.feedsByRegion(served, regions).get(regions.getLast())).extracting(FeedTimespan::source)
                .containsExactly("merged", "testamerica");
        assertThat(BrowserDataReader.read(tempDir.resolve("north-america.bin")).notice())
                .contains("testamerica 2026-01-01").doesNotContain("alpha", "beta");
    }

    // Harbour, where no train departs, is a station of the city all the same
    @Test
    void aCityIsTheStationsItStartsAt() throws IOException {
        BrowserDataReader.BrowserData read = writeAndRead(GtfsTestFixtures.load(tempDir, "cityham").served());

        assertThat(read.cities()).containsOnlyKeys("city:cityham");
        assertThat(read.cities().get("city:cityham")).map(station -> read.stations().get(station).getId())
                .containsExactly("cityham:C1", "cityham:C2", "cityham:C3");
    }

    @Test
    void stationsKeepTheirNamesCountriesAndCoordinates() throws IOException {
        ServedGraph served = GtfsTestFixtures.load(tempDir, "kappa", "lambda").served();

        List<Station> stations = writeAndRead(served).stations();

        assertThat(stations).hasSize(served.store().stations().size());
        for (Station read : stations) {
            Station original = served.station(read.getId());
            assertThat(read.getName()).isEqualTo(original.getName());
            assertThat(read.getCountry()).isEqualTo(original.getCountry());
            assertThat(read.getLatitude()).isCloseTo(original.getLatitude(), offset(COORDINATE_TOLERANCE_DEG));
            assertThat(read.getLongitude()).isCloseTo(original.getLongitude(), offset(COORDINATE_TOLERANCE_DEG));
        }
        assertThat(stations).extracting(Station::getCountry).contains("KA", "LA");
    }

    // The trip runs every day, so its days alone would make its departure regular: the file must keep the server's
    // flag instead, which counts days the file may leave out (#47)
    @Test
    void regularDeparturesAreTheServersNotWorkedOutFromTheFilesDays() throws IOException {
        List<String> ids = List.of("x:A", "x:B");
        DayPatterns.Builder dayPatterns = new DayPatterns.Builder();
        int everyDay = dayPatterns.intern(ServiceDays.EVERY_DAY);
        TimetableStore.Parts parts = BrowserDataReader.withoutTripNames(StationTable.of(ids),
                new int[] {0, 2}, new int[] {0, 1}, new int[] {3600, TimetableStore.NO_LEG},
                new int[] {TimetableStore.NO_LEG, 4200}, EventAccess.allOpen(2), dayPatterns.build(),
                new int[] {everyDay}, new byte[1]);
        TimetableStore noneRegular = TimetableStore.of(parts, new long[1]);
        assertThat(writeAndReadHandBuilt(noneRegular).store().isRegularDeparture(0)).isFalse();
    }

    // Trip 0 runs past midnight (seconds over 24 h) and leaves B 10 s before it arrives there: a negative difference.
    // Trip 1 runs the same profile an hour later, and trip 2 has no time at all; every second must come back (#49)
    @Test
    void timesPastMidnightAndNegativeDifferencesReadBackExactly() throws IOException {
        int noLeg = TimetableStore.NO_LEG;
        List<String> ids = List.of("x:A", "x:B", "x:C");
        DayPatterns.Builder dayPatterns = new DayPatterns.Builder();
        int everyDay = dayPatterns.intern(ServiceDays.EVERY_DAY);
        TimetableStore.Parts parts = BrowserDataReader.withoutTripNames(StationTable.of(ids),
                new int[] {0, 3, 6, 8}, new int[] {0, 1, 2, 0, 1, 2, 0, 1},
                new int[] {86_000, 89_990, noLeg, 89_600, 93_590, noLeg, noLeg, noLeg},
                new int[] {noLeg, 90_000, 100_000, noLeg, 93_600, 103_600, noLeg, noLeg},
                EventAccess.allOpen(8), dayPatterns.build(), new int[] {everyDay, everyDay, everyDay}, new byte[3]);
        TimetableStore store = TimetableStore.of(parts, new long[] {0b11011});
        assertThat(searchView(writeAndReadHandBuilt(store).store())).containsExactlyElementsOf(searchView(store));
    }

    // Trip 0's times are whole minutes, trip 1's are not, and it is the only one with a rare departure
    @Test
    void wholeMinutesSecondsAndARareDepartureReadBackExactly() throws IOException {
        int noLeg = TimetableStore.NO_LEG;
        DayPatterns.Builder dayPatterns = new DayPatterns.Builder();
        int everyDay = dayPatterns.intern(ServiceDays.EVERY_DAY);
        int oneDay = dayPatterns.intern(ServiceDays.of(BitSet.valueOf(new long[] {1}), 20_000));
        TimetableStore.Parts parts = BrowserDataReader.withoutTripNames(
                StationTable.of(List.of("x:A", "x:B", "x:C")), new int[] {0, 3, 6}, new int[] {0, 1, 2, 2, 1, 0},
                new int[] {36_000, 37_800, noLeg, 35_990, 37_805, noLeg},
                new int[] {noLeg, 37_680, 39_600, noLeg, 37_801, 39_601}, EventAccess.allOpen(6), dayPatterns.build(),
                new int[] {oneDay, everyDay}, new byte[2]);
        TimetableStore store = TimetableStore.of(parts, new long[] {0b001011});
        assertThat(searchView(writeAndReadHandBuilt(store).store())).containsExactlyElementsOf(searchView(store));
    }

    // A zero byte ends each of the file's texts, so one inside a text is left out
    @Test
    void aZeroByteInAStationTextIsLeftOut() throws IOException {
        TimetableStore.Parts parts = BrowserDataReader.withoutTripNames(StationTable.of(List.of("x:A")),
                new int[] {0}, new int[0], new int[0], new int[0], EventAccess.allOpen(0),
                new DayPatterns.Builder().build(), new int[0], new byte[0]);
        TimetableStore store = TimetableStore.of(parts, new long[0]);
        Station station = Station.builder().id("x:A").name("Wi\0en").country("A\0T").build();
        ServedGraph served = new ServedGraph(Map.of("x:A", station), TripInfos.EMPTY, store, List.of(),
                StationSearchIndex.Index.EMPTY, LineNetwork.timetabled(store), Cities.NONE);
        Path file = tempDir.resolve("browser-data.bin");

        BrowserDataFile.write(served, StoreRegion.of(served).getFirst(), List.of(), file);

        assertThat(BrowserDataReader.read(file).stations()).extracting(Station::getName, Station::getCountry)
                .containsExactly(tuple("Wien", "AT"));
    }

    // IDs that share the first bytes of a character, a stop twice in a row, and more time profiles in turn than a
    // sequence's list of recent ones holds, some of them again right away
    @Test
    void sharedCharacterStartsRepeatedStopsAndManyProfilesInTurnReadBackExactly() throws IOException {
        List<String> ids = List.of("x:é", "x:è", "x:😀", "x:😂");
        int[] stops = {0, 0, 1, 1, 2, 3, 0};
        int[] profiles = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 0, 1, 9, 9, 8, 0, 5};
        int events = profiles.length * stops.length;
        int[] firstEvents = IntStream.rangeClosed(0, profiles.length).map(trip -> trip * stops.length).toArray();
        int[] stations = IntStream.range(0, events).map(event -> stops[event % stops.length]).toArray();
        int[] arrivals = filled(events);
        int[] departures = filled(events);
        for (int event = 0; event < events; event++) {
            int arrival = 3600 + event * 600;
            int stop = event % stops.length;
            if (stop > 0) arrivals[event] = arrival;
            if (stop < stops.length - 1) departures[event] = arrival + 60 * (1 + profiles[event / stops.length]);
        }
        DayPatterns.Builder dayPatterns = new DayPatterns.Builder();
        int[] tripDays = new int[profiles.length];
        Arrays.fill(tripDays, dayPatterns.intern(ServiceDays.EVERY_DAY));
        TimetableStore.Parts parts = BrowserDataReader.withoutTripNames(StationTable.of(ids), firstEvents, stations,
                departures, arrivals, EventAccess.allOpen(events), dayPatterns.build(), tripDays,
                new byte[profiles.length]);
        TimetableStore store = TimetableStore.of(parts, new long[events / Long.SIZE + 1]);

        BrowserDataReader.BrowserData read = writeAndReadHandBuilt(store);

        assertThat(read.stations()).extracting(Station::getId).containsExactlyElementsOf(ids);
        assertThat(searchView(read.store())).containsExactlyElementsOf(searchView(store));
    }

    // A trip names its days in two bytes
    @Test
    void moreDayPatternsThanTwoBytesTellApartAreRefused() {
        int trips = (1 << 16) + 1;
        DayPatterns.Builder dayPatterns = new DayPatterns.Builder();
        int[] tripDayPattern = IntStream.rangeClosed(1, trips)
                .map(days -> dayPatterns.intern(ServiceDays.of(BitSet.valueOf(new long[] {days}), 0))).toArray();
        TimetableStore.Parts parts = BrowserDataReader.withoutTripNames(StationTable.of(List.of("x:A")),
                IntStream.rangeClosed(0, trips).toArray(), new int[trips], filled(trips), filled(trips),
                EventAccess.allOpen(trips), dayPatterns.build(), tripDayPattern, new byte[trips]);
        TimetableStore store = TimetableStore.of(parts, new long[trips / Long.SIZE + 1]);

        assertThatThrownBy(() -> writeAndReadHandBuilt(store)).isInstanceOf(IllegalStateException.class)
                .hasMessage("65537 day patterns, at most 65536");
    }

    /** A served graph of this store alone, with a bare station for each of its stations. */
    private static ServedGraph served(TimetableStore store) {
        Map<String, Station> stations = IntStream.range(0, store.stations().size())
                .mapToObj(station -> store.stations().id(station))
                .collect(Collectors.toMap(id -> id, id -> Station.builder().id(id).build()));
        return new ServedGraph(stations, TripInfos.EMPTY, store, List.of(), StationSearchIndex.Index.EMPTY,
                LineNetwork.timetabled(store), Cities.NONE);
    }

    private static int[] filled(int events) {
        int[] times = new int[events];
        Arrays.fill(times, TimetableStore.NO_LEG);
        return times;
    }

    @Test
    void theNoticeNamesTheLicenceAndEveryFeedWithItsDays() {
        List<FeedTimespan> feeds = List.of(feed("alpha", LocalDate.of(2026, 1, 1), LocalDate.of(2026, 12, 12)),
                feed("beta", LocalDate.of(2026, 3, 1), LocalDate.of(2026, 6, 30)));

        String notice = BrowserDataFile.notice("europe", feeds);

        assertThat(notice).contains("region europe", "Open Database License", "alpha 2026-01-01 2026-12-12",
                "beta 2026-03-01 2026-06-30");
    }

    private static FeedTimespan feed(String source, LocalDate firstDay, LocalDate lastDay) {
        return new FeedTimespan(source, new FeedValidity(firstDay, lastDay), List.of(), List.of());
    }

    private BrowserDataReader.BrowserData writeAndRead(ServedGraph served) throws IOException {
        Path file = tempDir.resolve("browser-data.bin");
        writeOnlyRegion(served, file);
        return BrowserDataReader.read(packAndUnpack(file));
    }

    /** A hand-built store has no trip IDs to take the feeds from, so its file is written without any. */
    private BrowserDataReader.BrowserData writeAndReadHandBuilt(TimetableStore store) throws IOException {
        Path file = tempDir.resolve("browser-data.bin");
        ServedGraph served = served(store);
        BrowserDataFile.write(served, StoreRegion.of(served).getFirst(), List.of(), file);
        return BrowserDataReader.read(packAndUnpack(file));
    }

    /** The file as a browser unpacks the server's quick file of it. */
    private static Path packAndUnpack(Path file) {
        Path unpacked = file.resolveSibling(file.getFileName() + ".unpacked");
        GtfsTestFixtures.nativeEngine().pack(file, packedPath(file));
        GtfsTestFixtures.nativeEngine().unpack(packedPath(file), unpacked);
        return unpacked;
    }

    private static Path packSmallAndUnpack(Path file) {
        Path packed = file.resolveSibling(file.getFileName() + ".pack");
        Path unpacked = file.resolveSibling(file.getFileName() + ".unpacked-pack");
        GtfsTestFixtures.nativeEngine().packSmall(file, packed);
        GtfsTestFixtures.nativeEngine().unpackSmall(packed, unpacked);
        return unpacked;
    }

    private static Path packedPath(Path file) {
        return file.resolveSibling(file.getFileName() + ".quick");
    }

    private static void assertSameButForPlaces(Path unpacked, Path file) throws IOException {
        try (BinaryBlocks.Reader read = new BinaryBlocks.Reader(unpacked, BrowserDataFile.FORMAT_VERSION);
             BinaryBlocks.Reader written = new BinaryBlocks.Reader(file, BrowserDataFile.FORMAT_VERSION)) {
            for (int block = 0; block < BLOCKS; block++) {
                if (WORD_BLOCKS.contains(block)) {
                    assertThat(read.longs()).as("block " + block).isEqualTo(written.longs());
                } else if (PLACE_BLOCKS.contains(block)) {
                    assertThat(read.bytes()).as("block " + block).hasSameSizeAs(written.bytes());
                } else {
                    assertThat(read.bytes()).as("block " + block).isEqualTo(written.bytes());
                }
            }
            read.checkAllRead();
        }
    }

    /** Writes the region's file with the region's feeds, as the browser data store does. */
    static void write(ServedGraph served, StoreRegion region, Path file) throws IOException {
        BrowserDataFile.write(served, region,
                StoreRegion.feedsByRegion(served, StoreRegion.of(served)).get(region), file);
    }

    /** Writes the file of the graph's only region. */
    static void writeOnlyRegion(ServedGraph served, Path file) throws IOException {
        List<StoreRegion> regions = StoreRegion.of(served);
        assertThat(regions).hasSize(1);
        write(served, regions.getFirst(), file);
    }

    /** The IDs of the region's stations, sorted. */
    private static List<String> stationIds(ServedGraph served, StoreRegion region) {
        return IntStream.range(region.firstStation(), region.endStation())
                .mapToObj(station -> served.store().stations().id(station)).sorted().toList();
    }

    /** The IDs of what a search can start from in the region, its stations and cities, sorted. */
    static List<String> startIds(ServedGraph served, StoreRegion region) {
        Stream<String> cities = served.cities().all().stream()
                .filter(city -> StoreRegion.regionOf(city.place()).equals(region.name())).map(City::id);
        return Stream.concat(stationIds(served, region).stream(), cities).sorted().toList();
    }

    /** A dump of rides as store positions with each position counted within the region, as its file counts them. */
    private static String inRegion(String dump, StoreRegion region) {
        return dump.lines().map(line -> {
            String[] fields = line.split(FIELD_SEPARATOR, -1);
            if (line.startsWith("#") || fields[POSITIONS_FIELD].isEmpty()) return line;
            fields[POSITIONS_FIELD] = Arrays.stream(fields[POSITIONS_FIELD].split(RIDE_SEPARATOR))
                    .map(ride -> {
                        String[] positions = ride.split(" ");
                        return (Integer.parseInt(positions[0]) - region.firstTrip()) + " "
                                + (Integer.parseInt(positions[1]) - region.firstEvent()) + " "
                                + (Integer.parseInt(positions[2]) - region.firstEvent());
                    })
                    .collect(Collectors.joining(" | "));
            return String.join(FIELD_SEPARATOR, fields);
        }).collect(Collectors.joining("\n", "", "\n"));
    }

    /** One line per event, trip and station with every value the search reads from the store. */
    private static List<String> searchView(TimetableStore store) {
        List<String> lines = new ArrayList<>();
        for (int event = 0; event < store.eventCount(); event++) {
            lines.add("event " + event + " trip " + store.tripOf(event) + " station " + store.station(event)
                    + " arr " + store.arrivalSeconds(event) + " dep " + store.departureSeconds(event)
                    + " regular " + store.isRegularDeparture(event) + " board " + store.access().mayBoard(event)
                    + " alight " + store.access().mayAlight(event));
        }
        for (int trip = 0; trip < store.tripCount(); trip++) {
            ServiceDays days = store.dayPatterns().days(store.dayPattern(trip));
            lines.add("trip " + trip + " events " + store.firstEvent(trip) + "-" + store.endEvent(trip)
                    + " days " + (days == ServiceDays.EVERY_DAY ? "every day" : days.epochDays().boxed().toList()));
        }
        for (int station = 0; station < store.stations().size(); station++) {
            List<String> departures = new ArrayList<>();
            for (int position = store.departuresStart(station); position < store.departuresEnd(station); position++) {
                int event = store.departureEventAt(position);
                departures.add(store.departureSeconds(event) + "@" + event);
            }
            lines.add("station " + station + " " + store.stations().id(station) + " next "
                    + store.nextStationCount(station) + " trips " + store.stoppingTripCount(station, NetworkMode.LIVE)
                    + " departures " + departures);
        }
        return lines;
    }
}

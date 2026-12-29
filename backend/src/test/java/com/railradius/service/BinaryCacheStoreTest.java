package com.railradius.service;

import com.railradius.model.Station;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.within;

class BinaryCacheStoreTest {

    // Little-endian, after the magic
    private static final int FORMAT_VERSION_OFFSET = 4;
    // After the magic and the format version
    private static final int HASH_OFFSET = 8;
    // zeta's services run from 2026-01-05 to 2026-03-29
    private static final LocalDate ZETA_FIRST_DAY = LocalDate.of(2026, 1, 5);
    private static final LocalDate ZETA_LAST_DAY = LocalDate.of(2026, 3, 29);

    @TempDir
    Path tempDir;

    static List<List<String>> feedCombinations() {
        return SearchSnapshotTest.feedCombinations();
    }

    @ParameterizedTest
    @MethodSource("feedCombinations")
    void aGraphRestoredFromTheBinaryCacheSearchesAndAnswersLikeTheParsedOne(List<String> feeds) throws IOException {
        TransitGraph parsed = GtfsTestFixtures.load(tempDir, feeds.toArray(String[]::new));

        TransitGraph restored = TransitGraph.withToday(GtfsTestFixtures.TODAY);
        restored.serve(store().load().orElseThrow());

        assertThat(SearchSnapshotTest.dump(restored)).isEqualTo(SearchSnapshotTest.dump(parsed));
        assertThat(restored.getAllStations()).isEqualTo(parsed.getAllStations());
        // The translated names are part of what the index finds a station by
        assertThat(restored.served().searchIndex().words().words())
                .isEqualTo(parsed.served().searchIndex().words().words());
        for (String stopId : parsed.getAllStations().keySet()) {
            assertThat(restored.nextStationCount(stopId)).as(stopId).isEqualTo(parsed.nextStationCount(stopId));
        }
        TimetableStore parsedStore = parsed.timetableStore();
        for (int trip = 0; trip < parsedStore.tripCount(); trip++) {
            String tripId = parsedStore.tripId(trip);
            assertThat(restored.timetableStore().tripId(trip)).isEqualTo(tripId);
            assertThat(restored.served().tripInfo(trip)).as(tripId).isEqualTo(parsed.served().tripInfo(trip));
        }
    }

    @Test
    void howLongEachFeedRunsIsStoredWithTheServedData() throws IOException {
        TransitGraph parsed = GtfsTestFixtures.load(tempDir, "alpha", "zeta");

        TransitGraph restored = TransitGraph.withToday(GtfsTestFixtures.TODAY);
        restored.serve(store().load().orElseThrow());

        assertThat(restored.feedTimespans()).isEqualTo(parsed.feedTimespans());
        // alpha has no calendar, so its trains run every day and never end
        assertThat(restored.feedTimespans()).extracting(FeedTimespan::source, FeedTimespan::validity)
                .containsExactly(tuple("zeta", new FeedValidity(ZETA_FIRST_DAY, ZETA_LAST_DAY)));
    }

    @Test
    void eachStationKeepsTheRegionOfItsNetwork() throws IOException {
        RailNetwork network = GtfsTestFixtures.networkWithWorldBorders(tempDir, "alpha", "testamerica");
        store().save(network.servedData(Math.toIntExact(GtfsTestFixtures.TODAY.toEpochDay())), List.of(),
                ZipsHash.start(List.of()), () -> {});

        assertThat(store().load().orElseThrow().stations())
                .filteredOn(station -> station.getId().equals("alpha:A1") || station.getId().equals("testamerica:AM1"))
                .extracting(Station::getId, Station::getRegion)
                .containsExactlyInAnyOrder(tuple("alpha:A1", "europe"), tuple("testamerica:AM1", "north-america"));
    }

    @Test
    void theNamesToShowAreStoredBesideTheFeedsNames() throws IOException {
        BinaryCacheStore.BinaryCacheData data = GtfsTestFixtures.network(tempDir, "alpha").servedData(0)
                .withDisplayNames(Map.of("alpha:A1", "Alphastadt"));
        store().save(data, List.of(), ZipsHash.start(List.of()), () -> {});

        BinaryCacheStore.BinaryCacheData restored = store().load().orElseThrow();
        assertThat(restored.displayNames()).isEqualTo(data.displayNames());
        assertThat(restored.stations()).isEqualTo(data.stations());
    }

    @Test
    void nothingStaysBehindWhenTheCheckRunsOutOfMemory() throws IOException {
        BinaryCacheStore.BinaryCacheData data = GtfsTestFixtures.network(tempDir, "alpha").servedData(0);

        assertThatThrownBy(() -> store().save(data, List.of(), ZipsHash.start(List.of()), () -> {
            throw new OutOfMemoryError("too much");
        })).isInstanceOf(OutOfMemoryError.class);

        try (Stream<Path> files = Files.walk(tempDir)) {
            assertThat(files.map(Path::toString)).noneMatch(name -> name.endsWith(".part"));
        }
    }

    @Test
    void theDirectionsOfAJoinedTrainsPartsAreStored() throws IOException {
        BinaryCacheStore.BinaryCacheData data = GtfsTestFixtures.network(tempDir, "psi").servedData(0);
        store().save(data, List.of(), ZipsHash.start(List.of()), () -> {});

        TripInfos restored = store().load().orElseThrow().tripInfos();
        assertThat(IntStream.range(0, restored.size()).mapToObj(restored::get))
                .anyMatch(info -> !info.earlier().isEmpty())
                .containsExactlyElementsOf(
                        IntStream.range(0, restored.size()).mapToObj(data.tripInfos()::get).toList());
    }

    @Test
    void theStationsAloneAreReadLikeTheWholeStoreReadsThem() throws IOException {
        GtfsTestFixtures.load(tempDir, "alpha", "beta");

        assertThat(BinaryCacheStore.readStations(binaryFile()))
                .isEqualTo(store().load().orElseThrow().stations());
    }

    @Test
    void aBinaryCacheOfAnotherFormatVersionIsNotRead() throws IOException {
        GtfsTestFixtures.load(tempDir, "alpha", "beta");
        try (RandomAccessFile file = new RandomAccessFile(binaryFile().toFile(), "rw")) {
            file.seek(FORMAT_VERSION_OFFSET);
            file.write(StoreLayout.FORMAT_VERSION + 1);
        }

        assertThat(store().load()).isEmpty();
    }

    @Test
    void aTruncatedBinaryCacheIsNotRead() throws IOException {
        GtfsTestFixtures.load(tempDir, "alpha", "beta");
        try (FileChannel channel = FileChannel.open(binaryFile(), StandardOpenOption.WRITE)) {
            channel.truncate(channel.size() - 1);
        }

        assertThat(store().load()).isEmpty();
    }

    @Test
    void savingTheStoreRecordsWhenAndFromWhichZipsItWasBuilt() throws IOException {
        GtfsTestFixtures.load(tempDir, "alpha", "beta");

        BuildInfo info = BuildInfo.read(BuildInfo.fileOf(binaryFile())).orElseThrow();

        assertThat(info.inputs()).containsExactly("gtfs_alpha.zip", "gtfs_beta.zip");
        assertThat(info.builtAt()).isCloseTo(Instant.now(), within(1, ChronoUnit.MINUTES));
        assertThat(info.isOf(headerHash())).isTrue();
    }

    @Test
    void theBuildInfoOfAnotherBuildDoesNotMatchTheStore() throws IOException {
        GtfsTestFixtures.load(tempDir, "alpha", "beta");
        // As after rolling back the store without its build info
        try (RandomAccessFile file = new RandomAccessFile(binaryFile().toFile(), "rw")) {
            file.seek(HASH_OFFSET);
            int hashByte = file.read();
            file.seek(HASH_OFFSET);
            file.write(~hashByte);
        }

        BuildInfo info = BuildInfo.read(BuildInfo.fileOf(binaryFile())).orElseThrow();

        assertThat(info.isOf(headerHash())).isFalse();
    }

    /** The binary cache that loading the feeds wrote. */
    private BinaryCacheStore store() {
        return GtfsTestFixtures.binaryCacheStore(tempDir);
    }

    private byte[] headerHash() throws IOException {
        try (BinaryBlocks.Reader in = new BinaryBlocks.Reader(binaryFile(), StoreLayout.FORMAT_VERSION)) {
            return in.hash();
        }
    }

    private Path binaryFile() {
        return tempDir.resolve("gtfs-store.bin");
    }

    @Test
    void nothingStaysBehindWhenTheFileCannotBeWritten() throws IOException {
        BinaryCacheStore.BinaryCacheData data = new BinaryCacheStore.BinaryCacheData(null, null, null, null, null,
                null);

        store().save(data, List.of(), ZipsHash.start(List.of()), () -> {});

        try (Stream<Path> files = Files.list(tempDir)) {
            assertThat(files.filter(file -> file.toString().endsWith(".part"))).isEmpty();
        }
    }
}

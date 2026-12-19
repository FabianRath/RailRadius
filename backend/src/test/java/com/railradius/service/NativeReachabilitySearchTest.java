package com.railradius.service;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

/**
 * The Rust engine through FFM (#273) finds exactly what the Java search finds: the recordings of
 * {@link SearchSnapshotTest}, in every mode and over both horizons. It needs the engine's native library
 * ({@code scripts/engine.sh build}); without it these tests are skipped, except in CI, where they fail.
 */
class NativeReachabilitySearchTest {

    // Relative to backend/, where Maven runs the tests
    private static final Path ENGINE_DIR = Path.of("../engine/target/release");
    private static final String START_ID = "alpha:A1";

    private static NativeEngine engine;

    @TempDir
    Path tempDir;

    @BeforeAll
    static void loadEngine() {
        engine = NativeEngine.load(ENGINE_DIR).orElse(null);
        if (System.getenv("CI") != null) {
            assertThat(engine).as("the engine's library in %s", ENGINE_DIR.toAbsolutePath()).isNotNull();
        }
        assumeThat(engine).as("the engine's library, from scripts/engine.sh build").isNotNull();
    }

    @ParameterizedTest
    @MethodSource("com.railradius.service.SearchSnapshotTest#feedCombinations")
    void searchesFromEveryStationMatchTheRecordings(List<String> feeds) throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, feeds.toArray(String[]::new));

        for (SearchSnapshot.RideFormat format : List.of(SearchSnapshot.RideFormat.TRIP_IDS,
                SearchSnapshot.RideFormat.STATIONS_AND_TIMES)) {
            assertThat(dump(graph, format, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS).lines()).as(format.name())
                    .containsExactlyElementsOf(Files.readAllLines(SearchSnapshotTest.recording(feeds, format)));
        }
        assertThat(dump(graph, SearchSnapshot.RideFormat.TRIP_IDS, NetworkMode.LIVE, SearchHorizon.WHOLE_TIMETABLE))
                .as("whole timetable").isEqualTo(SearchSnapshotTest.dump(graph, SearchSnapshot.RideFormat.TRIP_IDS,
                        NetworkMode.LIVE, SearchHorizon.WHOLE_TIMETABLE));
    }

    @ParameterizedTest
    @MethodSource("com.railradius.service.SearchSnapshotTest#theoreticalCombinations")
    void theoreticalSearchesMatchTheRecordings(List<String> feeds) throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, feeds.toArray(String[]::new));

        assertThat(dump(graph, SearchSnapshot.RideFormat.TRIP_IDS, NetworkMode.THEORETICAL, SearchHorizon.FOUR_WEEKS))
                .isEqualTo(SearchSnapshotTest.dump(graph, SearchSnapshot.RideFormat.TRIP_IDS,
                        NetworkMode.THEORETICAL));
    }

    @Test
    void eachRoundHandsOutWhatTheJavaSearchHandsOut() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "alpha", "beta");
        List<Map<String, CompactResult.PathSummary>> nativeRounds = new ArrayList<>();
        List<Map<String, CompactResult.PathSummary>> javaRounds = new ArrayList<>();

        new NativeReachabilitySearch(graph, engine).search(START_ID, 3, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS, CompactReachabilitySearch.NO_DEADLINE, nativeRounds::add);
        GtfsTestFixtures.search(graph).search(START_ID, 3, 0, 180, CompactReachabilitySearch.NO_DEADLINE,
                javaRounds::add);

        assertThat(nativeRounds).isNotEmpty().isEqualTo(javaRounds);
    }

    @Test
    void searchPastItsDeadlineIsRefusedAndTheNextOneStillFindsEverything() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "alpha", "beta");
        NativeReachabilitySearch search = new NativeReachabilitySearch(graph, engine);

        assertThatThrownBy(() -> search.search(START_ID, 3, 0, 180, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS,
                Duration.ZERO, round -> { })).isInstanceOf(SearchRefusal.class);
        assertThat(GtfsTestFixtures.journeys(search.search(START_ID, 3, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS, CompactReachabilitySearch.NO_DEADLINE, round -> { })))
                .isEqualTo(GtfsTestFixtures.journeys(GtfsTestFixtures.search(graph).search(START_ID, 3, 0, 180,
                        CompactReachabilitySearch.NO_DEADLINE, round -> { })));
    }

    @Test
    void searchAfterALoadSearchesTheNewStore() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve("first"), "alpha", "beta");
        NativeReachabilitySearch search = new NativeReachabilitySearch(graph, engine);
        search.search(START_ID, 1, 0, 180, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS,
                CompactReachabilitySearch.NO_DEADLINE, round -> { });

        graph.serve(GtfsTestFixtures.binaryCacheStore(writtenStore("germany")).load().orElseThrow());

        assertThat(GtfsTestFixtures.journeys(search.search("germany:GK", 2, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS, CompactReachabilitySearch.NO_DEADLINE, round -> { })))
                .isNotEmpty()
                .isEqualTo(GtfsTestFixtures.journeys(GtfsTestFixtures.search(graph).search("germany:GK", 2, 0,
                        180, CompactReachabilitySearch.NO_DEADLINE, round -> { })));
    }

    @Test
    void networkModeHasNoTimedSearch() throws IOException {
        NativeReachabilitySearch search =
                new NativeReachabilitySearch(GtfsTestFixtures.load(tempDir, "alpha"), engine);

        assertThatThrownBy(() -> search.search(START_ID, 1, 0, 180, NetworkMode.NETWORK, SearchHorizon.FOUR_WEEKS,
                CompactReachabilitySearch.NO_DEADLINE, round -> { })).isInstanceOf(IllegalArgumentException.class);
    }

    private Path writtenStore(String feed) throws IOException {
        Path dir = tempDir.resolve(feed);
        GtfsTestFixtures.load(dir, feed);
        return dir;
    }

    private static String dump(TransitGraph graph, SearchSnapshot.RideFormat format, NetworkMode mode,
                               SearchHorizon horizon) throws IOException {
        StringWriter out = new StringWriter();
        new SearchSnapshot(graph, new NativeReachabilitySearch(graph, engine), format, mode, horizon)
                .writeEveryStation(out);
        return out.toString();
    }
}

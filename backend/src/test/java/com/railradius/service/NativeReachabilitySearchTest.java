package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static com.railradius.service.GtfsTestFixtures.liveOptions;
import static com.railradius.service.SearchAdmissionTest.assertRefused;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The search on the Rust engine through FFM (#273). What it finds from every station is held to the recordings by
 * {@link SearchSnapshotTest}; these check how it hands that out.
 */
class NativeReachabilitySearchTest {

    private static final String START_ID = "alpha:A1";

    @TempDir
    Path tempDir;

    @Test
    void pathsHandedOutAfterEachRoundAddUpToTheResult() throws IOException {
        List<Map<String, CompactResult.PathSummary>> rounds = new ArrayList<>();

        CompactResult result = search(GtfsTestFixtures.load(tempDir, "alpha", "beta"), START_ID, 3, rounds);

        Map<String, CompactResult.PathSummary> handedOut = new HashMap<>();
        int previousTransfers = -1;
        for (Map<String, CompactResult.PathSummary> round : rounds) {
            List<Integer> transfers = round.values().stream()
                    .map(CompactResult.PathSummary::transfers).distinct().toList();
            assertThat(transfers).hasSize(1);
            assertThat(transfers.getFirst()).isGreaterThan(previousTransfers);
            previousTransfers = transfers.getFirst();
            round.forEach((stopId, path) -> assertThat(handedOut.put(stopId, path)).isNull());
        }
        Map<String, CompactResult.PathSummary> found = new HashMap<>();
        result.forEachStation(found::put);
        found.remove(START_ID);
        assertThat(handedOut).isEqualTo(found);
    }

    // The cache serves fewer transfers from a search with more, so a round may not depend on how many follow it
    @Test
    void resultCutToFewerTransfersEqualsASearchWithThem() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "germany", "france", "switzerland", "netherlands",
                "poland", "alpha", "beta");
        // One native timetable for all searches: a new one per search is built and never closed
        NativeReachabilitySearch search = GtfsTestFixtures.search(graph);
        for (String startId : graph.getAllStations().keySet()) {
            CompactResult most = liveResult(search, startId, SearchOptions.MAX_TRANSFERS);
            for (int maxTransfers = 0; maxTransfers < SearchOptions.MAX_TRANSFERS; maxTransfers++) {
                assertThat(GtfsTestFixtures.journeys(most.withMaxTransfers(maxTransfers)))
                        .as("%s with %d transfers", startId, maxTransfers)
                        .isEqualTo(GtfsTestFixtures.journeys(liveResult(search, startId, maxTransfers)));
            }
        }
    }

    // The stopped search's scratch is reused by the next one
    @Test
    void searchPastItsDeadlineStopsBeforeItsNextRoundAndTheNextOneStillFindsEverything() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "alpha", "beta");
        NativeReachabilitySearch search = GtfsTestFixtures.search(graph);
        List<Map<String, CompactResult.PathSummary>> rounds = new ArrayList<>();

        assertRefused(() -> search.search(liveOptions(START_ID, 3), Duration.ZERO, rounds::add),
                SearchRefusal.Reason.TOO_SLOW);
        assertThat(rounds).isEmpty();
        assertThat(GtfsTestFixtures.journeys(liveResult(search, START_ID, 3)))
                .isNotEmpty()
                .isEqualTo(GtfsTestFixtures.journeys(GtfsTestFixtures.liveResult(graph, START_ID, 3)));
    }

    // OT2 runs back into O1, but the start is no arrival to transfer from or to hand out
    @Test
    void startStationKeepsOnlyItsEmptyPathThoughATrainReturnsToIt() throws IOException {
        List<Map<String, CompactResult.PathSummary>> rounds = new ArrayList<>();

        CompactResult result = search(GtfsTestFixtures.load(tempDir, "omega"), "omega:O1", 2, rounds);

        assertThat(rounds).noneMatch(round -> round.containsKey("omega:O1"));
        assertThat(result.path("omega:O1")).contains(new CompactResult.PathSummary(0, 0, false, false));
        assertThat(result.journey("omega:O1").rideList().rides()).isEmpty();
    }

    // germany:GK is not in the first store, so a search on its stale copy would find nothing
    @Test
    void searchAfterALoadSearchesTheNewStore() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve("first"), "alpha", "beta");
        NativeReachabilitySearch search = GtfsTestFixtures.search(graph);
        liveResult(search, START_ID, 1);

        graph.serve(GtfsTestFixtures.binaryCacheStore(writtenStore("germany")).load().orElseThrow());

        assertThat(GtfsTestFixtures.journeys(liveResult(search, "germany:GK", 2)))
                .isNotEmpty()
                .isEqualTo(GtfsTestFixtures.journeys(GtfsTestFixtures.liveResult(graph, "germany:GK", 2)));
    }

    // The server runs for weeks: a new day needs new day masks, though the store is the same. eta's trains end on
    // 31 January
    @Test
    void searchOnANewDayRunsOnANewTimetable() throws IOException {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-01-31T22:59:00Z"));
        TransitGraph graph = new TransitGraph(now::get);
        GtfsTestFixtures.dataService(tempDir, graph, "eta").loadFromFiles();
        NativeReachabilitySearch search = GtfsTestFixtures.search(graph);
        assertThat(liveResult(search, "eta:H1", 1).path("eta:H2")).isPresent();

        now.set(Instant.parse("2026-01-31T23:01:00Z"));

        assertThat(liveResult(search, "eta:H1", 1).path("eta:H2")).isEmpty();
    }

    @Test
    void theDefaultTimetableIsBuiltOnceTheServerIsUpAndTheFirstSearchRunsOnIt() throws IOException {
        NativeReachabilitySearch search = GtfsTestFixtures.search(GtfsTestFixtures.load(tempDir, "alpha"));

        search.prepareDefaultTimetable();
        List<Object> built = timetables(search);
        liveResult(search, START_ID, 1);

        assertThat(built).hasSize(1);
        assertThat(timetables(search)).containsExactlyElementsOf(built);
    }

    @Test
    void noTimetableIsBuiltWithoutData() {
        NativeReachabilitySearch search = GtfsTestFixtures.search(new TransitGraph());

        search.prepareDefaultTimetable();

        assertThat(timetables(search)).isEmpty();
    }

    @Test
    void networkModeHasNoTimedSearch() throws IOException {
        NativeReachabilitySearch search = GtfsTestFixtures.search(GtfsTestFixtures.load(tempDir, "alpha"));

        SearchOptions network =
                new SearchOptions(START_ID, 1, 0, 180, NetworkMode.NETWORK, SearchHorizon.FOUR_WEEKS);

        assertThatThrownBy(() -> search.search(network, NativeReachabilitySearch.NO_DEADLINE, round -> { }))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void serverWithoutTheEngineLibraryDoesNotStart() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "alpha");
        Path noLibrary = Files.createDirectory(tempDir.resolve("no-library"));

        assertThatThrownBy(() -> new NativeReachabilitySearch(graph, noLibrary.toString(), 2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("scripts/engine.sh build");
    }

    private Path writtenStore(String feed) throws IOException {
        Path dir = tempDir.resolve(feed);
        GtfsTestFixtures.load(dir, feed);
        return dir;
    }

    private static List<Object> timetables(NativeReachabilitySearch search) {
        return List.copyOf(((Map<?, ?>) ReflectionTestUtils.getField(search, "timetables")).values());
    }

    private static CompactResult search(TransitGraph graph, String startId, int maxTransfers,
                                        List<Map<String, CompactResult.PathSummary>> rounds) {
        return GtfsTestFixtures.search(graph).search(liveOptions(startId, maxTransfers),
                NativeReachabilitySearch.NO_DEADLINE, rounds::add);
    }

    private static CompactResult liveResult(NativeReachabilitySearch search, String startId, int maxTransfers) {
        return search.search(liveOptions(startId, maxTransfers), NativeReachabilitySearch.NO_DEADLINE, round -> { });
    }
}

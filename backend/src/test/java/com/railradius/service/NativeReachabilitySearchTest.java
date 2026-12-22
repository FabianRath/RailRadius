package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The search on the Rust engine through FFM (#273). What it finds from every station is held to the recordings by
 * {@link SearchSnapshotTest}; these check how it hands that out.
 */
class NativeReachabilitySearchTest {

    private static final String START_ID = "alpha:A1";
    private static final int A_DAY_MINUTES = 24 * 60;
    private static final int LONGEST_MIN_WAIT_MINUTES = 1300;

    @TempDir
    Path tempDir;

    @Test
    void pathsHandedOutAfterEachRoundAddUpToTheResult() throws IOException {
        List<Map<String, CompactResult.PathSummary>> rounds = new ArrayList<>();

        CompactResult result = search(GtfsTestFixtures.load(tempDir, "alpha", "beta"), START_ID, 3, rounds);

        Map<String, List<CompactResult.PathSummary>> handedOut = new HashMap<>();
        int previousTransfers = -1;
        for (Map<String, CompactResult.PathSummary> round : rounds) {
            List<Integer> transfers = round.values().stream()
                    .map(CompactResult.PathSummary::transfers).distinct().toList();
            assertThat(transfers).hasSize(1);
            assertThat(transfers.getFirst()).isGreaterThan(previousTransfers);
            previousTransfers = transfers.getFirst();
            round.forEach((stopId, path) -> handedOut.computeIfAbsent(stopId, id -> new ArrayList<>()).add(path));
        }
        Map<String, List<CompactResult.PathSummary>> found = new HashMap<>();
        result.forEachStation(found::put);
        found.remove(START_ID);
        assertThat(handedOut).isEqualTo(found);
    }

    // The cache serves fewer transfers from a search with more, so a round may not depend on how many follow it
    @Test
    void resultCutToFewerTransfersEqualsASearchWithThem() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "germany", "france", "switzerland", "netherlands",
                "poland", "alpha", "beta");
        for (String startId : graph.getAllStations().keySet()) {
            CompactResult most = GtfsTestFixtures.liveResult(graph, startId, SearchOptions.MAX_TRANSFERS);
            for (int maxTransfers = 0; maxTransfers < SearchOptions.MAX_TRANSFERS; maxTransfers++) {
                assertThat(GtfsTestFixtures.journeys(most.withMaxTransfers(maxTransfers)))
                        .as("%s with %d transfers", startId, maxTransfers)
                        .isEqualTo(GtfsTestFixtures.journeys(GtfsTestFixtures.liveResult(graph, startId,
                                maxTransfers)));
            }
        }
    }

    // V1 reaches D1 at 08:30, W1 leaves it at 08:00: under an hour earlier is no 23.5 h wait past midnight. The
    // minimum wait rules out V2 (10:30) → W1 (21.5 h) but not V2 → W2 at 09:00 (22.5 h). Waits this long are beyond
    // the API's ceiling (SearchRequestValidator), so this calls the search directly.
    @Test
    void trainLeavingLessThanAnHourBeforeTheArrivalIsNotCaughtTheNextDay() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "gamma", "delta");

        CompactResult result = GtfsTestFixtures.search(graph).search("gamma:G3", 1, LONGEST_MIN_WAIT_MINUTES,
                A_DAY_MINUTES, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS, NativeReachabilitySearch.NO_DEADLINE,
                round -> { });

        assertThat(result.paths("delta:D3")).isNotEmpty();
        assertThat(result.paths("delta:D2")).isEmpty();
    }

    // The stopped search's scratch is reused by the next one
    @Test
    void searchPastItsDeadlineStopsBeforeItsNextRoundAndTheNextOneStillFindsEverything() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "alpha", "beta");
        NativeReachabilitySearch search = GtfsTestFixtures.search(graph);
        List<Map<String, CompactResult.PathSummary>> rounds = new ArrayList<>();

        assertThatThrownBy(() -> search.search(START_ID, 3, 0, 180, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS,
                Duration.ZERO, rounds::add))
                .isInstanceOfSatisfying(SearchRefusal.class,
                        refusal -> assertThat(refusal.refusalReason()).isEqualTo(SearchRefusal.Reason.TOO_SLOW));
        assertThat(rounds).allMatch(round -> round.values().stream().allMatch(path -> path.transfers() == 0));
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
        assertThat(result.paths("omega:O1")).containsExactly(new CompactResult.PathSummary(0, 0, false, false));
        assertThat(result.journey("omega:O1", 0).path().getConnections()).isEmpty();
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

    @Test
    void networkModeHasNoTimedSearch() throws IOException {
        NativeReachabilitySearch search = GtfsTestFixtures.search(GtfsTestFixtures.load(tempDir, "alpha"));

        assertThatThrownBy(() -> search.search(START_ID, 1, 0, 180, NetworkMode.NETWORK, SearchHorizon.FOUR_WEEKS,
                NativeReachabilitySearch.NO_DEADLINE, round -> { })).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void serverWithoutTheEngineLibraryDoesNotStart() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "alpha");
        Path noLibrary = Files.createDirectory(tempDir.resolve("no-library"));

        assertThatThrownBy(() -> new NativeReachabilitySearch(graph, noLibrary.toString()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("scripts/engine.sh build");
    }

    private Path writtenStore(String feed) throws IOException {
        Path dir = tempDir.resolve(feed);
        GtfsTestFixtures.load(dir, feed);
        return dir;
    }

    private static CompactResult search(TransitGraph graph, String startId, int maxTransfers,
                                        List<Map<String, CompactResult.PathSummary>> rounds) {
        return GtfsTestFixtures.search(graph).search(startId, maxTransfers, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS, NativeReachabilitySearch.NO_DEADLINE, rounds::add);
    }

    private static CompactResult liveResult(NativeReachabilitySearch search, String startId, int maxTransfers) {
        return search.search(startId, maxTransfers, 0, 180, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS,
                NativeReachabilitySearch.NO_DEADLINE, round -> { });
    }
}

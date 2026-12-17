package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CompactReachabilitySearchTest {

    private static final String START_ID = "alpha:A1";
    private static final int A_DAY_MINUTES = 24 * 60;
    private static final int LONGEST_MIN_WAIT_MINUTES = 1300;
    private static final int RESUMED_MAX_TRANSFERS = 3;

    @Test
    void pathsHandedOutAfterEachRoundAddUpToTheResult(@TempDir Path tempDir) throws IOException {
        CompactReachabilitySearch search =
                GtfsTestFixtures.search(GtfsTestFixtures.load(tempDir, "alpha", "beta"));
        List<Map<String, CompactResult.PathSummary>> rounds = new ArrayList<>();

        CompactResult result = search.search(START_ID, 3, 0, 180,
                CompactReachabilitySearch.NO_DEADLINE, rounds::add);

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

    // #187: a round never changes the earlier ones, so a search that stops after a round and goes on later finds
    // what a fresh search finds, at the stop and at the end
    @Test
    void searchGoingOnRoundByRoundFindsWhatFreshSearchesFind(@TempDir Path tempDir) throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "germany", "france", "switzerland", "netherlands",
                "poland", "alpha", "beta");
        CompactReachabilitySearch search = GtfsTestFixtures.search(graph);
        for (String startId : graph.getAllStations().keySet()) {
            for (int stopAfter = 0; stopAfter <= RESUMED_MAX_TRANSFERS; stopAfter++) {
                CompactReachabilitySearch.RoundSearch running = search.start(startId, RESUMED_MAX_TRANSFERS, 0, 180,
                        NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS, CompactReachabilitySearch.NO_DEADLINE,
                                new SearchCounters());
                for (int round = 0; round <= stopAfter; round++) running.nextRound(paths -> { });

                assertThat(GtfsTestFixtures.journeys(running.result().withMaxTransfers(stopAfter)))
                        .as("%s after round %d", startId, stopAfter)
                        .isEqualTo(GtfsTestFixtures.journeys(freshResult(search, startId, stopAfter)));
                while (running.nextRound(paths -> { })) {
                    continue;
                }
                assertThat(GtfsTestFixtures.journeys(running.result()))
                        .as("%s going on after round %d", startId, stopAfter)
                        .isEqualTo(GtfsTestFixtures.journeys(freshResult(search, startId, RESUMED_MAX_TRANSFERS)));
                running.close();
            }
        }
    }

    // The cache serves fewer transfers from a search with more, so a round may not depend on how many follow it:
    // the rounds of a search allowing the most transfers board exactly what a search stopping there boards
    @Test
    void roundsBoardTheSameWhateverTheMaxTransfers(@TempDir Path tempDir) throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "germany", "france", "switzerland", "netherlands",
                "poland", "alpha", "beta");
        CompactReachabilitySearch search = GtfsTestFixtures.search(graph);
        for (String startId : graph.getAllStations().keySet()) {
            for (int maxTransfers = 0; maxTransfers < SearchOptions.MAX_TRANSFERS; maxTransfers++) {
                SearchCounters longest = new SearchCounters();
                CompactReachabilitySearch.RoundSearch running = search.start(startId, SearchOptions.MAX_TRANSFERS,
                        0, 180, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS, CompactReachabilitySearch.NO_DEADLINE,
                                longest);
                for (int round = 0; round <= maxTransfers; round++) running.nextRound(paths -> { });
                running.close();
                SearchCounters fresh = new SearchCounters();
                CompactReachabilitySearch.RoundSearch stopping = search.start(startId, maxTransfers, 0, 180,
                        NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS, CompactReachabilitySearch.NO_DEADLINE, fresh);
                while (stopping.nextRound(paths -> { })) {
                    continue;
                }
                stopping.close();

                assertThat(fresh.boardings).as("%s with %d transfers", startId, maxTransfers)
                        .isEqualTo(longest.boardings);
            }
        }
    }

    private static CompactResult freshResult(CompactReachabilitySearch search, String startId, int maxTransfers) {
        return search.search(startId, maxTransfers, 0, 180, CompactReachabilitySearch.NO_DEADLINE, round -> { });
    }

    // V1 reaches D1 at 08:30, W1 leaves it at 08:00: under an hour earlier is no 23.5 h wait past midnight. The
    // minimum wait rules out V2 (10:30) → W1 (21.5 h) but not V2 → W2 at 09:00 (22.5 h). Waits this long are beyond
    // the API's ceiling (SearchRequestValidator), so this calls the search directly.
    @Test
    void trainLeavingLessThanAnHourBeforeTheArrivalIsNotCaughtTheNextDay(@TempDir Path tempDir) throws IOException {
        CompactReachabilitySearch search =
                GtfsTestFixtures.search(GtfsTestFixtures.load(tempDir, "gamma", "delta"));

        CompactResult result = search.search("gamma:G3", 1, LONGEST_MIN_WAIT_MINUTES, A_DAY_MINUTES,
                CompactReachabilitySearch.NO_DEADLINE, round -> { });

        assertThat(result.paths("delta:D3")).isNotEmpty();
        assertThat(result.paths("delta:D2")).isEmpty();
    }

    @Test
    void searchPastItsDeadlineStopsBeforeItsNextRound(@TempDir Path tempDir) throws IOException {
        CompactReachabilitySearch search =
                GtfsTestFixtures.search(GtfsTestFixtures.load(tempDir, "alpha", "beta"));
        List<Map<String, CompactResult.PathSummary>> rounds = new ArrayList<>();

        assertThatThrownBy(() -> search.search(START_ID, 3, 0, 180, Duration.ZERO, rounds::add))
                .isInstanceOfSatisfying(SearchRefusal.class,
                        refusal -> assertThat(refusal.refusalReason()).isEqualTo(SearchRefusal.Reason.TOO_SLOW));
        assertThat(rounds).allMatch(round -> round.values().stream().allMatch(path -> path.transfers() == 0));
    }

    // OT2 runs back into O1, but the start is no arrival to transfer from or to hand out
    @Test
    void startStationKeepsOnlyItsEmptyPathThoughATrainReturnsToIt(@TempDir Path tempDir) throws IOException {
        CompactReachabilitySearch search = GtfsTestFixtures.search(GtfsTestFixtures.load(tempDir, "omega"));
        List<Map<String, CompactResult.PathSummary>> rounds = new ArrayList<>();

        CompactResult result = search.search("omega:O1", 2, 0, 180,
                CompactReachabilitySearch.NO_DEADLINE, rounds::add);

        assertThat(rounds).noneMatch(round -> round.containsKey("omega:O1"));
        assertThat(result.paths("omega:O1")).containsExactly(new CompactResult.PathSummary(0, 0, false));
        assertThat(result.journey("omega:O1", 0).path().getConnections()).isEmpty();
    }
}

package com.railradius.service;

import com.railradius.service.SearchRequestValidator.SearchRequest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static com.railradius.service.GtfsTestFixtures.VISITOR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StartCountsTest {

    private static final String ALPHA_CENTRAL = "alpha:A1";
    private static final String ALPHA_WEST = "alpha:A4";
    private static final int BUDGET = 1_000;

    @TempDir
    static Path graphDir;

    // No test changes it
    private static TransitGraph graph;

    @TempDir
    Path tempDir;

    private SearchRequestValidator validator;
    private StartCounts starts;
    private UsageCounts usage;

    @BeforeAll
    static void loadFixture() throws IOException {
        graph = GtfsTestFixtures.load(graphDir, "alpha");
    }

    @BeforeEach
    void setUp() {
        validator = new SearchRequestValidator(graph);
        starts = startCounts();
        usage = new UsageCounts(graph, new SearchRateLimiter(BUDGET, 1, () -> 0L), validator, starts,
                tempDir.resolve("usage-counts.json").toString());
    }

    @Test
    void serverAndBrowserSearchesAreCountedPerStartAndSettingsMostSearchedFirst() {
        usage.countServerSearch(validator.validate(request(ALPHA_WEST, 1, null)));
        usage.countBrowserSearch(VISITOR, request(ALPHA_CENTRAL, 2, null));
        usage.countServerSearch(validator.validate(request(ALPHA_CENTRAL, 2, null)));
        usage.countBrowserSearch(VISITOR, request(ALPHA_CENTRAL, 2, 3.5));

        assertThat(starts.mostSearched()).containsExactly(
                new StartCounts.StartCount(ALPHA_CENTRAL, "Alpha Central", 2, 5, 180, null, 2),
                new StartCounts.StartCount(ALPHA_CENTRAL, "Alpha Central", 2, 5, 180, 210, 1),
                new StartCounts.StartCount(ALPHA_WEST, "Alpha West", 1, 5, 180, null, 1));
    }

    @Test
    void aBrowserReportFromAnUnknownStationIsRefusedAndNothingCounted() {
        assertThatThrownBy(() -> usage.countBrowserSearch(VISITOR, request("alpha:NOPE", 1, null)))
                .isInstanceOf(SearchRefusal.class);

        assertThat(starts.mostSearched()).isEmpty();
        assertThat(usage.perDay()).isEmpty();
    }

    @Test
    void countsSurviveARestartAndKeepCountingOnTop() {
        starts.count(validator.validate(request(ALPHA_CENTRAL, 1, null)));
        starts.save();

        StartCounts after = startCounts();
        after.load();
        after.count(validator.validate(request(ALPHA_CENTRAL, 1, null)));

        assertThat(after.mostSearched())
                .containsExactly(new StartCounts.StartCount(ALPHA_CENTRAL, "Alpha Central", 1, 5, 180, null, 2));
    }

    // A script reporting made-up settings can't fill the heap
    @Test
    void newStartsBeyondTheLimitAreNotCountedButKnownOnesStillAre() {
        int waits = SearchOptions.MAX_TRANSFER_WAIT_MINUTES + 1;
        for (int i = 0; i < StartCounts.MAX_STARTS; i++) {
            starts.count(new SearchOptions(ALPHA_CENTRAL, 1, i / waits, waits - 1, NetworkMode.LIVE,
                    SearchHorizon.FOUR_WEEKS, i % waits + 1));
        }
        SearchOptions known = new SearchOptions(ALPHA_CENTRAL, 1, 0, waits - 1, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS, 1);

        starts.count(validator.validate(request(ALPHA_WEST, 1, null)));
        starts.count(known);

        assertThat(starts.mostSearched()).hasSize(StartCounts.MAX_STARTS);
        assertThat(starts.mostSearched().getFirst().searches()).isEqualTo(2);
    }

    private StartCounts startCounts() {
        return new StartCounts(graph, tempDir.resolve("start-counts.json").toString());
    }

    private static SearchRequest request(String stationId, int maxTransfers, Double maxJourneyHours) {
        return new SearchRequest(stationId, maxTransfers, 5, 180, maxJourneyHours, null, null);
    }
}

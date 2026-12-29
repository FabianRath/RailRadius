package com.railradius.service;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static com.railradius.service.GtfsTestFixtures.VISITOR;
import static com.railradius.service.GtfsTestFixtures.liveOptions;
import static org.assertj.core.api.Assertions.assertThat;

class ReachabilityCacheTest {

    private static final String START_ID = "alpha:A1";
    private static final int MAX_TRANSFERS = 3;
    // Around midnight on the timetables' clock, an hour ahead of UTC
    private static final Instant LAST_EVENING = Instant.parse("2026-01-31T22:59:00Z");
    private static final Instant NEXT_DAY = Instant.parse("2026-01-31T23:01:00Z");

    @TempDir
    static Path tempDir;

    static TransitGraph gtfs;

    @BeforeAll
    static void loadFixture() throws Exception {
        gtfs = GtfsTestFixtures.load(tempDir, "alpha", "beta");
    }

    // B20, B21: a shortcut must return exactly what the search returns
    @Test
    void lowerTransferCountsCutFromAStoredResultEqualTheirOwnSearch() {
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(gtfs);
        store(gtfs, cache, key(MAX_TRANSFERS));

        for (int transfers = 0; transfers < MAX_TRANSFERS; transfers++) {
            CompactResult cutDown = cache.get(key(transfers)).orElseThrow();
            CompactResult searched = GtfsTestFixtures.liveResult(gtfs, START_ID, transfers);
            assertThat(cache.contains(key(transfers))).isTrue();
            assertThat(GtfsTestFixtures.journeys(cutDown)).as("%d transfers", transfers)
                    .isEqualTo(GtfsTestFixtures.journeys(searched));
            assertThat(cutDown.stationCount()).isEqualTo(searched.stationCount());
        }
        assertThat(cache.getStats()).containsEntry("rawPathCacheEntries", 1L);
    }

    // B9
    @Test
    void storedResultsBeyondTheMaximumAreEvicted() {
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(gtfs, 1);

        store(gtfs, cache, key(0));
        store(gtfs, cache, key(1));

        assertThat(cache.getStats()).containsEntry("rawPathCacheEntries", 1L);
    }

    // B9
    @Test
    void reloadingGtfsDropsStoredResults(@TempDir Path dir) throws Exception {
        TransitGraph graph = new TransitGraph();
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(graph);
        GtfsDataService dataService = GtfsTestFixtures.dataService(dir, graph, cache, "alpha", "beta");
        dataService.loadFromFiles();
        store(graph, cache, key(1));

        dataService.loadFromFiles();

        assertThat(cache.contains(key(1))).isFalse();
        assertThat(cache.getStats()).containsEntry("rawPathCacheEntries", 0L);
    }

    // #19: a search that ran on the graph from before a reload can store its result after the reload cleared them
    @Test
    void aResultSearchedBeforeAReloadIsNotServedAfterIt(@TempDir Path dir) throws Exception {
        TransitGraph graph = new TransitGraph();
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(graph);
        GtfsDataService dataService = GtfsTestFixtures.dataService(dir, graph, cache, "alpha", "beta");
        dataService.loadFromFiles();
        CompactResult searchedBefore = GtfsTestFixtures.liveResult(graph, START_ID, 2);

        dataService.loadFromFiles();
        cache.put(key(2), searchedBefore);

        assertThat(cache.get(key(2))).isEmpty();
        assertThat(cache.contains(key(1))).as("cut down from it").isFalse();
        assertThat(cache.getStats()).containsEntry("rawPathCacheEntries", 0L);
    }

    // Eta's trains run for the last time on 31 January
    @Test
    void aStoredResultDoesNotOutliveItsDay(@TempDir Path dir) throws Exception {
        AtomicReference<Instant> now = new AtomicReference<>(LAST_EVENING);
        TransitGraph graph = new TransitGraph(now::get);
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(graph);
        GtfsTestFixtures.dataService(dir, graph, cache, "eta").loadFromFiles();
        store(graph, cache, etaKey(1));
        assertThat(cache.get(etaKey(1)).orElseThrow().paths("eta:H2")).isNotEmpty();

        now.set(NEXT_DAY);

        assertThat(cache.contains(etaKey(1))).as("also asked by the warmer").isFalse();
        assertThat(cache.contains(etaKey(0))).as("cut down from it").isFalse();
        store(graph, cache, etaKey(1));
        assertThat(cache.get(etaKey(1)).orElseThrow().paths("eta:H2")).as("searched again").isEmpty();
    }

    // Else the results of one day would hold the places of the next day's until each is pushed out
    @Test
    void theFirstResultOfADayFreesTheMemoryOfTheDayBefore(@TempDir Path dir) throws Exception {
        AtomicReference<Instant> now = new AtomicReference<>(LAST_EVENING);
        TransitGraph graph = new TransitGraph(now::get);
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(graph);
        GtfsTestFixtures.dataService(dir, graph, cache, "eta").loadFromFiles();
        store(graph, cache, etaKey(0));
        store(graph, cache, etaKey(2));
        assertThat(cache.getStats()).containsEntry("rawPathCacheEntries", 2L);

        now.set(NEXT_DAY);
        store(graph, cache, etaKey(1));

        assertThat(cache.getStats()).containsEntry("rawPathCacheEntries", 1L);
        assertThat(cache.contains(etaKey(1))).isTrue();
    }

    @Test
    void aSearchThatRunsOverMidnightIsNotStoredForTheNewDay(@TempDir Path dir) throws Exception {
        AtomicReference<Instant> now = new AtomicReference<>(LAST_EVENING);
        TransitGraph graph = new TransitGraph(now::get);
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(graph);
        GtfsTestFixtures.dataService(dir, graph, cache, "eta").loadFromFiles();
        SearchAdmission.SearchListener midnightInTheFirstRound = new SearchAdmission.SearchListener() {
            @Override
            public void roundPaths(Map<String, CompactResult.PathSummary> paths) {
                now.set(NEXT_DAY);
            }
        };

        GtfsTestFixtures.admission(graph, cache).admit(VISITOR, etaKey(1), midnightInTheFirstRound);

        assertThat(now).hasValue(NEXT_DAY);
        assertThat(cache.contains(etaKey(1))).isFalse();
        assertThat(cache.getStats()).containsEntry("rawPathCacheEntries", 0L);
    }

    @Test
    void lookupsAreCountedAsHitCutDownOrMissAndEntriesAreGauged() {
        MeterRegistry meters = new SimpleMeterRegistry();
        ReachabilityCache cache = new ReachabilityCache(gtfs, GtfsTestFixtures.RAW_CACHE_MAX_ENTRIES, meters);
        // Admission looks the result up twice, before the search and again with the permit
        store(gtfs, cache, key(MAX_TRANSFERS));

        cache.get(key(MAX_TRANSFERS));
        cache.get(key(1));
        cache.get(liveOptions("beta:B1", 1));

        assertThat(lookups(meters, "hit")).isEqualTo(1);
        assertThat(lookups(meters, "cut-down")).isEqualTo(1);
        assertThat(lookups(meters, "miss")).isEqualTo(3);
        assertThat(meters.get("railradius.cache.entries").gauge().value()).isEqualTo(1);
    }

    private static double lookups(MeterRegistry meters, String result) {
        return meters.get("railradius.cache.lookups").tag("result", result).counter().count();
    }

    private static void store(TransitGraph graph, ReachabilityCache cache, SearchOptions options) {
        GtfsTestFixtures.admission(graph, cache).admit(VISITOR, options, SearchAdmission.SearchListener.NONE);
    }

    private static SearchOptions etaKey(int transfers) {
        return liveOptions("eta:H1", transfers);
    }

    private static SearchOptions key(int transfers) {
        return liveOptions(START_ID, transfers);
    }
}

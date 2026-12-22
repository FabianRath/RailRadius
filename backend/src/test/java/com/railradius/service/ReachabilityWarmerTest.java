package com.railradius.service;

import com.github.benmanes.caffeine.cache.Cache;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;

import static com.railradius.service.Eventually.eventually;
import static com.railradius.service.GtfsTestFixtures.VISITOR;
import static com.railradius.service.GtfsTestFixtures.WARM_CLIENT_INTERVAL_SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReachabilityWarmerTest {

    private static final SearchAdmission.Client OTHER_VISITOR = new SearchAdmission.Client("198.51.100.7", false);

    @Test
    void warmingCachesEachHigherTransferCountUpToTheConfiguredMaximum(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "alpha", "beta");
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(graph);
        SearchAdmission admission = GtfsTestFixtures.admission(graph, cache);
        ReachabilityWarmer warmer = warmer(cache, admission, 2);
        SearchOptions queried = new SearchOptions("alpha:A1", 0, 0, 180, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS);
        admission.admit(VISITOR, queried, SearchAdmission.SearchListener.NONE);

        warmer.warmHigherTransferCounts(VISITOR, queried);

        assertThat(cache.contains(queried.withMaxTransfers(1))).isTrue();
        assertThat(cache.contains(queried.withMaxTransfers(2))).isTrue();
        assertThat(cache.contains(queried.withMaxTransfers(3))).isFalse();
        assertThat(warmer.getWarmingInProgress()).isEmpty();
    }

    @Test
    void warmingStoresOnlyTheMaximumTransferCount(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "alpha", "beta");
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(graph);
        SearchAdmission admission = GtfsTestFixtures.admission(graph, cache);
        ReachabilityWarmer warmer = warmer(cache, admission, 3);

        warmer.warmHigherTransferCounts(VISITOR, new SearchOptions("alpha:A1", 0, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS));

        assertThat(cache.getStats()).containsEntry("rawPathCacheEntries", 1L);
        assertThat(cache.contains(new SearchOptions("alpha:A1", 3, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS))).isTrue();
    }

    // GHSA-q6rp-7p59-mv6h: any other wait would give a client a fresh warm key per request
    @Test
    void warmingSkipsASearchWithAnotherWaitAtChanges(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "alpha", "beta");
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(graph);
        SearchAdmission admission = GtfsTestFixtures.admission(graph, cache);
        ReachabilityWarmer warmer = warmer(cache, admission, 1);
        SearchOptions queried = new SearchOptions("alpha:A1", 0, 5, 180, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS);

        warmer.warmHigherTransferCounts(VISITOR, queried);

        assertThat(cache.contains(queried.withMaxTransfers(1))).isFalse();
    }

    // #274: only the default horizon is warmed
    @Test
    void warmingSkipsASearchOverTheWholeTimetable(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "alpha", "beta");
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(graph);
        SearchAdmission admission = GtfsTestFixtures.admission(graph, cache);
        ReachabilityWarmer warmer = warmer(cache, admission, 1);
        SearchOptions queried = new SearchOptions("alpha:A1", 0, 0, 180, NetworkMode.LIVE,
                SearchHorizon.WHOLE_TIMETABLE);

        warmer.warmHigherTransferCounts(VISITOR, queried);

        assertThat(cache.contains(queried.withMaxTransfers(1))).isFalse();
    }

    // GHSA-q6rp-7p59-mv6h
    @Test
    void aClientSetsOffOneWarmSearchPerInterval(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "alpha", "beta");
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(graph);
        SearchAdmission admission = GtfsTestFixtures.admission(graph, cache);
        ReachabilityWarmer warmer = warmer(cache, admission, 1);

        warmer.warmHigherTransferCounts(VISITOR, new SearchOptions("alpha:A1", 0, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS));
        warmer.warmHigherTransferCounts(VISITOR, new SearchOptions("alpha:A4", 0, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS));
        warmer.warmHigherTransferCounts(OTHER_VISITOR, new SearchOptions("beta:B1", 0, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS));

        assertThat(cache.contains(new SearchOptions("alpha:A1", 1, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS))).isTrue();
        assertThat(cache.contains(new SearchOptions("alpha:A4", 1, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS))).isFalse();
        assertThat(cache.contains(new SearchOptions("beta:B1", 1, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS))).isTrue();
    }

    // The privacy policy (legal.html → Search limit) promises an IP address is gone 200 s after its last search
    @Test
    void aClientKeyIsKeptNoLongerThanThePrivacyPolicyAllows(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "alpha", "beta");
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(graph);
        SearchAdmission admission = GtfsTestFixtures.admission(graph, cache);

        assertThatThrownBy(() -> new ReachabilityWarmer(cache, admission, 201, new SimpleMeterRegistry()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ... and gone by then even if no other warm search comes to clean up
    @Test
    void aClientKeyIsDroppedOnTimeWithoutAnotherWarmSearch(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "alpha", "beta");
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(graph);
        SearchAdmission admission = GtfsTestFixtures.admission(graph, cache);
        long clientIntervalSeconds = 2;
        ReachabilityWarmer warmer = warmer(cache, admission, 1, clientIntervalSeconds);

        warmer.warmHigherTransferCounts(VISITOR, new SearchOptions("alpha:A1", 0, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS));
        assertThat(cache.contains(new SearchOptions("alpha:A1", 1, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS))).as("warmed").isTrue();

        assertThat(eventually(() -> recentClientCount(warmer) == 0)).isTrue();
    }

    // GHSA-q6rp-7p59-mv6h: a second warm search would take the permit kept for visitors
    @Test
    void onlyOneWarmSearchRunsAtATime(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "alpha", "beta");
        SearchOptions second = new SearchOptions("beta:B1", 0, 0, 180, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS);
        ReachabilityWarmer[] warmerWhileStoring = new ReachabilityWarmer[1];
        // Sets off a second warm search, from another client, while the first stores its result
        ReachabilityCache cache = new ReachabilityCache(graph, GtfsTestFixtures.RAW_CACHE_MAX_ENTRIES,
                new SimpleMeterRegistry()) {
            @Override
            void put(SearchOptions key, CompactResult result) {
                super.put(key, result);
                if (key.startId().equals("alpha:A1")) {
                    warmerWhileStoring[0].warmHigherTransferCounts(OTHER_VISITOR, second);
                }
            }
        };
        SearchAdmission admission = GtfsTestFixtures.admission(graph, cache);
        warmerWhileStoring[0] = warmer(cache, admission, 1);

        warmerWhileStoring[0].warmHigherTransferCounts(VISITOR,
                new SearchOptions("alpha:A1", 0, 0, 180, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS));

        assertThat(cache.contains(new SearchOptions("alpha:A1", 1, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS))).isTrue();
        assertThat(cache.contains(second.withMaxTransfers(1))).isFalse();
        assertThat(warmerWhileStoring[0].getWarmingInProgress()).isEmpty();
    }

    @Test
    void warmingIsSkippedWhileNoSearchPermitIsFree(@TempDir Path dir) throws Exception {
        SearchGate gate = GtfsTestFixtures.gate(1, 1);
        TransitGraph graph = GtfsTestFixtures.load(dir, "alpha", "beta");
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(graph);
        SearchAdmission admission = GtfsTestFixtures.admission(graph, cache, gate);
        ReachabilityWarmer warmer = warmer(cache, admission, 1);
        SearchOptions queried = new SearchOptions("alpha:A1", 0, 0, 180, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS);

        try (HeldPermit ignored = new HeldPermit(gate)) {
            warmer.warmHigherTransferCounts(VISITOR, queried);
        }

        assertThat(cache.contains(queried.withMaxTransfers(1))).isFalse();
        assertThat(warmer.getWarmingInProgress()).isEmpty();
    }

    @Test
    void warmRunsAreCountedByOutcome(@TempDir Path dir) throws Exception {
        SearchGate gate = GtfsTestFixtures.gate(1, 1);
        TransitGraph graph = GtfsTestFixtures.load(dir, "alpha", "beta");
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(graph);
        SearchAdmission admission = GtfsTestFixtures.admission(graph, cache, gate);
        MeterRegistry meters = new SimpleMeterRegistry();
        ReachabilityWarmer warmer = warmer(cache, admission, 1, WARM_CLIENT_INTERVAL_SECONDS, meters);
        SearchOptions queried = new SearchOptions("alpha:A1", 0, 0, 180, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS);

        try (HeldPermit ignored = new HeldPermit(gate)) {
            warmer.warmHigherTransferCounts(VISITOR, queried);
        }
        warmer.warmHigherTransferCounts(OTHER_VISITOR, queried);

        assertThat(meters.get("railradius.warmer.runs").tag("outcome", "busy").counter().count()).isEqualTo(1);
        assertThat(meters.get("railradius.warmer.runs").tag("outcome", "warmed").counter().count()).isEqualTo(1);
    }

    private static ReachabilityWarmer warmer(ReachabilityCache cache, SearchAdmission admission, int maxTransfers) {
        return warmer(cache, admission, maxTransfers, WARM_CLIENT_INTERVAL_SECONDS);
    }

    private static ReachabilityWarmer warmer(ReachabilityCache cache, SearchAdmission admission, int maxTransfers,
                                             long clientIntervalSeconds) {
        return warmer(cache, admission, maxTransfers, clientIntervalSeconds, new SimpleMeterRegistry());
    }

    private static ReachabilityWarmer warmer(ReachabilityCache cache, SearchAdmission admission, int maxTransfers,
                                             long clientIntervalSeconds, MeterRegistry meters) {
        ReachabilityWarmer warmer = new ReachabilityWarmer(cache, admission, clientIntervalSeconds, meters);
        ReflectionTestUtils.setField(warmer, "predictiveMaxTransfers", maxTransfers);
        return warmer;
    }

    // The client keys in memory, expired ones not yet removed included
    private static long recentClientCount(ReachabilityWarmer warmer) {
        return ((Cache<?, ?>) ReflectionTestUtils.getField(warmer, "recentClients")).estimatedSize();
    }
}

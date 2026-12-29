package com.railradius.service;

import com.github.benmanes.caffeine.cache.Cache;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;

import static com.railradius.service.Eventually.eventually;
import static com.railradius.service.GtfsTestFixtures.VISITOR;
import static com.railradius.service.GtfsTestFixtures.WARM_CLIENT_INTERVAL_SECONDS;
import static com.railradius.service.GtfsTestFixtures.liveOptions;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReachabilityWarmerTest {

    private static final SearchAdmission.Client OTHER_VISITOR = new SearchAdmission.Client("198.51.100.7", false);

    @TempDir
    static Path tempDir;

    private static TransitGraph graph;

    private ReachabilityCache cache;
    private SearchAdmission admission;

    @BeforeAll
    static void loadFixture() throws Exception {
        graph = GtfsTestFixtures.load(tempDir, "alpha", "beta");
    }

    @BeforeEach
    void createCacheAndAdmission() {
        cache = GtfsTestFixtures.reachabilityCache(graph);
        admission = GtfsTestFixtures.admission(graph, cache);
    }

    @Test
    void warmingCachesEachHigherTransferCountUpToTheConfiguredMaximum() {
        ReachabilityWarmer warmer = warmer(cache, admission, 2);
        SearchOptions queried = liveOptions("alpha:A1", 0);
        admission.admit(VISITOR, queried, SearchAdmission.SearchListener.NONE);

        warmer.warmHigherTransferCounts(VISITOR, queried);

        assertThat(cache.contains(queried.withMaxTransfers(1))).isTrue();
        assertThat(cache.contains(queried.withMaxTransfers(2))).isTrue();
        assertThat(cache.contains(queried.withMaxTransfers(3))).isFalse();
        // The queried result and the warmed one with the most transfers, none between them
        assertThat(warmer.getCacheStats()).containsEntry("warmingInProgress", List.of())
                .containsEntry("warmingCount", 0).containsEntry("rawPathCacheEntries", 2L);
        assertThat(warmer.getWarmingInProgress()).isEmpty();
    }

    @Test
    void aSwitchedOffWarmerSearchesNothing() {
        ReachabilityWarmer warmer = new ReachabilityWarmer(cache, admission, false, 1, WARM_CLIENT_INTERVAL_SECONDS,
                new SimpleMeterRegistry());

        warmer.warmHigherTransferCounts(VISITOR, liveOptions("alpha:A1", 0));

        assertThat(cache.contains(liveOptions("alpha:A1", 1))).isFalse();
    }

    // GHSA-q6rp-7p59-mv6h: any other wait would give a client a fresh warm key per request
    @Test
    void warmingSkipsASearchWithAnotherWaitAtChanges() {
        ReachabilityWarmer warmer = warmer(cache, admission, 1);
        SearchOptions queried = new SearchOptions("alpha:A1", 0, 5, 180, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS);

        warmer.warmHigherTransferCounts(VISITOR, queried);

        assertThat(cache.contains(queried.withMaxTransfers(1))).isFalse();
    }

    // #274: only the default horizon is warmed
    @Test
    void warmingSkipsASearchOverTheWholeTimetable() {
        ReachabilityWarmer warmer = warmer(cache, admission, 1);
        SearchOptions queried = new SearchOptions("alpha:A1", 0, 0, 180, NetworkMode.LIVE,
                SearchHorizon.WHOLE_TIMETABLE);

        warmer.warmHigherTransferCounts(VISITOR, queried);

        assertThat(cache.contains(queried.withMaxTransfers(1))).isFalse();
    }

    // GHSA-q6rp-7p59-mv6h
    @Test
    void aClientSetsOffOneWarmSearchPerInterval() {
        ReachabilityWarmer warmer = warmer(cache, admission, 1);

        warmer.warmHigherTransferCounts(VISITOR, liveOptions("alpha:A1", 0));
        warmer.warmHigherTransferCounts(VISITOR, liveOptions("alpha:A4", 0));
        warmer.warmHigherTransferCounts(OTHER_VISITOR, liveOptions("beta:B1", 0));

        assertThat(cache.contains(liveOptions("alpha:A1", 1))).isTrue();
        assertThat(cache.contains(liveOptions("alpha:A4", 1))).isFalse();
        assertThat(cache.contains(liveOptions("beta:B1", 1))).isTrue();
    }

    // The privacy policy (legal.html → Search limit) promises an IP address is gone 200 s after its last search
    @Test
    void aClientKeyIsKeptNoLongerThanThePrivacyPolicyAllows() {
        assertThatThrownBy(() -> new ReachabilityWarmer(cache, admission, true, 5, 201, new SimpleMeterRegistry()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ... and gone by then even if no other warm search comes to clean up
    @Test
    void aClientKeyIsDroppedOnTimeWithoutAnotherWarmSearch() throws InterruptedException {
        long clientIntervalSeconds = 1;
        ReachabilityWarmer warmer = warmer(cache, admission, 1, clientIntervalSeconds);

        warmer.warmHigherTransferCounts(VISITOR, liveOptions("alpha:A1", 0));
        assertThat(cache.contains(liveOptions("alpha:A1", 1))).as("warmed").isTrue();

        assertThat(eventually(() -> recentClientCount(warmer) == 0)).isTrue();
    }

    // GHSA-q6rp-7p59-mv6h: a second warm search would take the permit kept for visitors
    @Test
    void onlyOneWarmSearchRunsAtATime() {
        SearchOptions second = liveOptions("beta:B1", 0);
        ReachabilityWarmer[] warmerWhileStoring = new ReachabilityWarmer[1];
        // Sets off a second warm search, from another client, while the first stores its result
        ReachabilityCache storing = new ReachabilityCache(graph, GtfsTestFixtures.RAW_CACHE_MAX_ENTRIES,
                new SimpleMeterRegistry()) {
            @Override
            void put(SearchOptions key, CompactResult result) {
                super.put(key, result);
                if (key.startId().equals("alpha:A1")) {
                    warmerWhileStoring[0].warmHigherTransferCounts(OTHER_VISITOR, second);
                }
            }
        };
        warmerWhileStoring[0] = warmer(storing, GtfsTestFixtures.admission(graph, storing), 1);

        warmerWhileStoring[0].warmHigherTransferCounts(VISITOR, liveOptions("alpha:A1", 0));

        assertThat(storing.contains(liveOptions("alpha:A1", 1))).isTrue();
        assertThat(storing.contains(second.withMaxTransfers(1))).isFalse();
        assertThat(warmerWhileStoring[0].getWarmingInProgress()).isEmpty();
    }

    @Test
    void aWarmRunIsSkippedWhileNoSearchPermitIsFreeAndRunsAreCountedByOutcome() throws InterruptedException {
        SearchGate gate = GtfsTestFixtures.gate(1, 1);
        SearchAdmission gated = GtfsTestFixtures.admission(graph, cache, gate);
        MeterRegistry meters = new SimpleMeterRegistry();
        ReachabilityWarmer warmer = warmer(cache, gated, 1, WARM_CLIENT_INTERVAL_SECONDS, meters);
        SearchOptions queried = liveOptions("alpha:A1", 0);

        try (HeldPermit ignored = new HeldPermit(gate)) {
            warmer.warmHigherTransferCounts(VISITOR, queried);
        }
        assertThat(cache.contains(queried.withMaxTransfers(1))).isFalse();
        assertThat(warmer.getWarmingInProgress()).isEmpty();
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
        return new ReachabilityWarmer(cache, admission, true, maxTransfers, clientIntervalSeconds, meters);
    }

    // The client keys in memory, expired ones not yet removed included
    private static long recentClientCount(ReachabilityWarmer warmer) {
        return ((Cache<?, ?>) ReflectionTestUtils.getField(warmer, "recentClients")).estimatedSize();
    }
}

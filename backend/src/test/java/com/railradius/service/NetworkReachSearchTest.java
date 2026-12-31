package com.railradius.service;

import com.railradius.dto.JourneyLeg;
import com.railradius.dto.ReachableStation;
import com.railradius.dto.ReachableStationSummary;
import com.railradius.service.SearchRequestValidator.SearchRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static com.railradius.service.GtfsTestFixtures.VISITOR;
import static com.railradius.service.GtfsTestFixtures.liveOptions;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.assertj.core.api.Assertions.tuple;

/** The network reach (#281): lines are stop patterns, a change is a station two of them share, times don't count. */
class NetworkReachSearchTest {

    private static final int MAX_TRANSFERS = 5;
    private static final String NETWORK = "network";

    @TempDir
    Path tempDir;

    @Test
    void stayingOnALineIsNoChange() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "theta");

        assertThat(transfers(graph, "theta:Q1", MAX_TRANSFERS)).containsExactly(
                entry("theta:Q1", 0), entry("theta:Q2", 0), entry("theta:Q3", 0), entry("theta:Q4", 0));
    }

    // E1 → E3 is one pattern of two trips, Y1 and Y2; Y3 leaves E3, S1 E4. E6 is one change away by X1 and X4,
    // whatever the 4.5 h wait between them
    @Test
    void aChangeIsAStationTwoLinesShareAndWaitsDoNotCount() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "epsilon");

        assertThat(transfers(graph, "epsilon:E1", MAX_TRANSFERS)).containsExactly(
                entry("epsilon:E1", 0), entry("epsilon:E2", 0), entry("epsilon:E3", 0), entry("epsilon:E4", 1),
                entry("epsilon:E5", 1), entry("epsilon:E6", 1), entry("epsilon:E7", 2));
        assertThat(transfers(graph, "epsilon:E1", 1)).doesNotContainKey("epsilon:E7");
    }

    // Alpha's Border Town (A3) and beta's (B1) are two feeds' stops, merged into one station by the load
    @Test
    void aChangeBetweenFeedsAtAMergedStationCounts() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "alpha", "beta");

        Map<String, Integer> reach = transfers(graph, "alpha:A1", MAX_TRANSFERS);

        assertThat(reach).containsEntry("beta:B2", 1);
        assertThat(reach).doesNotContainKey("alpha:A3");
    }

    // AT1 calls at AM1, AM2, AM3, the express AT3 of the same route at AM1, AM3, AM4: from AM2 it is one change to AM4
    @Test
    void anExpressAndAStoppingPatternOfOneRouteAreTwoLines() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "testamerica");

        assertThat(transfers(graph, "testamerica:AM2", MAX_TRANSFERS)).containsExactly(
                entry("testamerica:AM1", 0), entry("testamerica:AM2", 0), entry("testamerica:AM3", 0),
                entry("testamerica:AM4", 1));
    }

    @Test
    void theTripsOfAnExpiredFeedTakePart() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "beta", "mu");

        assertThat(transfers(graph, "beta:B1", MAX_TRANSFERS)).containsExactly(
                entry("beta:B1", 0), entry("mu:M1", 0), entry("mu:M2", 1), entry("mu:M3", 2));
    }

    // ZT1 leaves Z1 at 08:00, first in the store's order, and ZT7 at 08:30 over the same stops
    @Test
    void aLineIsNamedAfterItsTripWithTheMostDaysNotTheFirstOfTheDay() throws IOException {
        TransitGraph graph = GtfsTestFixtures.loadEdited(tempDir, "zeta", text -> text
                .replace("ZR,WD,ZT1", "ZR,WE,ZT1").replace("ZR,WE,ZT7", "ZR,WD,ZT7"));

        assertThat(namingTrip(graph, "zeta:Z1", "zeta:Z2")).isEqualTo("zeta:ZT7");
    }

    // The expired copy's ZT1 leaves an hour before zeta's and, on its rolling calendar, runs on more days
    @Test
    void aLineIsNamedAfterALiveTripBeforeATheoreticalOne() throws IOException {
        Path gtfsDir = Files.createDirectories(tempDir.resolve("gtfs"));
        Files.move(GtfsTestFixtures.editedZip(tempDir, "zeta", (file, text) -> text), gtfsDir.resolve("gtfs_zeta.zip"));
        Files.move(GtfsTestFixtures.editedZip(tempDir, "zeta", (file, text) -> text.replace("2026", "2025")
                        .replace("ZR,WD,ZT1", "ZR,ALL,ZT1").replace("ZT1,08:00:00,08:00:00", "ZT1,07:00:00,07:00:00")),
                gtfsDir.resolve("gtfs_zold.zip"));
        // No folders: the data service loads the zips already in tempDir/gtfs
        TransitGraph graph = GtfsTestFixtures.load(tempDir);

        assertThat(namingTrip(graph, "zeta:Z1", "zeta:Z2")).isEqualTo("zeta:ZT1");
    }

    /** The trip whose ride the network reach shows from the start to a station without a change. */
    private static String namingTrip(TransitGraph graph, String startId, String stationId) {
        CompactResult result = new NetworkReachSearch(graph).search(startId, 0, round -> { });
        return graph.served().store().tripId(result.rideList(stationId).rides().getFirst().trip());
    }

    @Test
    void theStreamSendsReachedStationsWithTheirChangesOnly() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "beta", "mu");
        CompactResult result = new NetworkReachSearch(graph).search("beta:B1", MAX_TRANSFERS, round -> { });

        ShownStations stations = new ShownStations("beta:B1", new JourneyLegBuilder(), NetworkMode.NETWORK);
        List<ReachableStationSummary> shown = stations.newInResult(result).stream().map(stations::summary).toList();

        assertThat(shown).extracting(ReachableStationSummary::getStopId, ReachableStationSummary::getTransfers)
                .containsExactlyInAnyOrder(tuple("mu:M1", 0),
                        tuple("mu:M2", 1),
                        tuple("mu:M3", 2));
        assertThat(shown).allSatisfy(station -> {
            assertThat(station.getTotalDurationMinutes()).isNull();
            assertThat(station.getEstimatedOnly()).isNull();
        });
    }

    @Test
    void aJourneyListsItsLinesAndChangeStationsWithoutTimes() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "alpha", "beta");
        ReachabilityService service = GtfsTestFixtures.reachabilityService(graph);

        ReachableStation journey = service.journey(VISITOR, request("alpha:A1", 1), "beta:B2").orElseThrow();

        assertThat(journey.getTransfers()).isEqualTo(1);
        assertThat(journey.getPath()).containsExactly("alpha:A1", "alpha:A2", "beta:B1", "beta:B2");
        assertThat(journey.getLegs()).extracting(JourneyLeg::getType, JourneyLeg::getFromStopId,
                        JourneyLeg::getToStopId, JourneyLeg::getTrainName)
                .containsExactly(tuple("TRAIN", "alpha:A1", "beta:B1", "RE1"),
                        tuple("TRANSFER", "beta:B1", "beta:B1", null),
                        tuple("TRAIN", "beta:B1", "beta:B2", "EN"));
        assertThat(journey.getTotalDurationMinutes()).isNull();
        assertThat(journey.getRunningDays()).isNull();
        assertThat(journey.getLegs()).allSatisfy(leg -> {
            assertThat(leg.getDepartureTime()).isNull();
            assertThat(leg.getArrivalTime()).isNull();
            assertThat(leg.getDurationMinutes()).isNull();
            assertThat(leg.getRunningDays()).isNull();
        });
    }

    @Test
    void aNetworkSearchIsStoredApartFromTheTimedOnes() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "beta", "mu");
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(graph);
        ReachabilityService service = GtfsTestFixtures.reachabilityService(graph, cache);

        assertThat(service.journey(VISITOR, request("beta:B1", 2), "mu:M3")).isPresent();
        assertThat(service.journey(VISITOR, request("beta:B1", 1), "mu:M3")).isEmpty();

        assertThat(cache.contains(new SearchOptions("beta:B1", 2, 0, 180, NetworkMode.NETWORK,
                SearchHorizon.FOUR_WEEKS))).isTrue();
        assertThat(cache.contains(liveOptions("beta:B1", 2))).isFalse();
    }

    private static Map<String, Integer> transfers(TransitGraph graph, String startId, int maxTransfers) {
        Map<String, Integer> transfers = new TreeMap<>();
        new NetworkReachSearch(graph).search(startId, maxTransfers, round -> { })
                .forEachStation((stationId, path) -> transfers.put(stationId, path.transfers()));
        return transfers;
    }

    private static SearchRequest request(String startId, int maxTransfers) {
        return new SearchRequest(startId, maxTransfers, null, null, null, NETWORK, null);
    }
}

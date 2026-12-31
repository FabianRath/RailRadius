package com.railradius.service;

import com.railradius.dto.JourneyLeg;
import com.railradius.dto.ReachableStation;
import com.railradius.dto.ReachableStationSummary;
import com.railradius.model.Station;
import com.railradius.service.SearchRequestValidator.SearchRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static com.railradius.service.GtfsTestFixtures.VISITOR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Rail lines without timetable in the network reach (#297), beside alpha's RE1 (A1 - A2 - B1) and beta's IC5 (B1 - B2):
 * the S7 from Alpha Central (A1) over Moss to Fern Hill, and a museum line from Fern Hill to Beta City (B2) and Quarry.
 */
class UntimedLinesTest {

    private static final int MAX_TRANSFERS = 5;
    private static final String NETWORK = "network";
    // The museum line's own platform at Fern Hill is about 60 m from the S7's
    private static final UntimedLineData LINES = new UntimedLineData(List.of(
            new UntimedLineData.Stop(1, "Alpha Central", 48.2010, 16.2010),
            new UntimedLineData.Stop(2, "Moss", 48.2100, 16.1000),
            new UntimedLineData.Stop(3, "Fern Hill", 48.2200, 16.0000),
            new UntimedLineData.Stop(4, "Fern Hill", 48.2205, 16.0005),
            new UntimedLineData.Stop(5, "Beta City Museum Line", 47.5002, 17.5002),
            new UntimedLineData.Stop(6, "Quarry", 47.4000, 17.6000)),
            List.of(new UntimedLineData.Line("S7", "Alpha Local", "Alpha Central", "Fern Hill", List.of(0, 1, 2)),
                    new UntimedLineData.Line("Museum line", null, null, null, List.of(3, 4, 5))));

    @TempDir
    Path tempDir;

    private TransitGraph graph;

    @BeforeEach
    void load() throws IOException {
        graph = GtfsTestFixtures.loadWithUntimedLines(tempDir, LINES, "alpha", "beta");
    }

    @Test
    void theNetworkReachReachesTheStationsOfALineWithoutTimetable() {
        assertThat(transfers("alpha:A1", NetworkMode.NETWORK)).containsExactly(
                entry("alpha:A1", 0), entry("alpha:A2", 0), entry("beta:B1", 0), entry("beta:B2", 1),
                entry("osm:2", 0), entry("osm:3", 0), entry("osm:6", 1));
    }

    @Test
    void theModesWithTimesNeverRideThem() {
        for (NetworkMode mode : List.of(NetworkMode.LIVE, NetworkMode.THEORETICAL)) {
            assertThat(transfers("alpha:A1", mode)).containsOnlyKeys("alpha:A1", "alpha:A2", "beta:B1", "beta:B2");
            assertThat(transfers("osm:2", mode)).containsOnlyKeys("osm:2");
        }
        assertThat(graph.getAllStations()).doesNotContainKey("osm:2");
    }

    @Test
    void theStationsOfTheirOwnAreNotListedForTheLabels() {
        CompactResult result = new NetworkReachSearch(graph).search("alpha:A1", MAX_TRANSFERS, round -> { });

        assertThat(shownStations().newInResult(result))
                .filteredOn(found -> !found.listed()).extracting(found -> found.station().getId())
                .containsExactlyInAnyOrder("osm:2", "osm:3", "osm:6");
    }

    // Beta City is one change away by RE1 and IC5 and by the S7 and the museum line: the trains with times win
    @Test
    void onlyStationsNoTimetabledPathReachesWithAsFewChangesAreMarked() {
        CompactResult result = new NetworkReachSearch(graph).search("alpha:A1", MAX_TRANSFERS, round -> { });

        ShownStations stations = shownStations();
        List<ReachableStationSummary> shown = stations.newInResult(result).stream().map(stations::summary).toList();

        assertThat(shown).extracting(ReachableStationSummary::getStopId, ReachableStationSummary::getUntimed)
                .containsExactlyInAnyOrder(tuple("alpha:A2", null), tuple("beta:B1", null), tuple("beta:B2", null),
                        tuple("osm:2", true), tuple("osm:3", true), tuple("osm:6", true));
    }

    @Test
    void theRoundsSendTheSameMarksAsTheResult() {
        Map<String, Boolean> untimedByRound = new TreeMap<>();
        CompactResult result = new NetworkReachSearch(graph).search("alpha:A1", MAX_TRANSFERS,
                round -> round.forEach((id, path) -> untimedByRound.put(id, path.untimed())));

        assertThat(untimedByRound).hasSize(result.stationCount() - 1).allSatisfy((id, untimed) ->
                assertThat(result.path(id).orElseThrow().untimed()).isEqualTo(untimed));
    }

    @Test
    void aJourneyNamesTheLineAndMarksItsLeg() {
        ReachableStation journey = GtfsTestFixtures.reachabilityService(graph)
                .journey(VISITOR, request("beta:B1"), "osm:2").orElseThrow();

        assertThat(journey.getPath()).containsExactly("beta:B1", "beta:B2", "osm:3", "osm:2");
        assertThat(journey.getLegs()).extracting(JourneyLeg::getType, JourneyLeg::getTrainName,
                        JourneyLeg::getHeadsign, JourneyLeg::getOperator, JourneyLeg::getUntimed)
                .containsExactly(tuple("TRAIN", "EN", "Beta City", "Beta Night", null),
                        tuple("TRANSFER", null, null, null, null),
                        tuple("TRAIN", "Museum line", "Fern Hill", null, true),
                        tuple("TRANSFER", null, null, null, null),
                        tuple("TRAIN", "S7", "Alpha Central", "Alpha Local", true));
    }

    // OSM often maps one direction only, yet trains run back too
    @Test
    void aLineIsRiddenBothWays() {
        ReachableStation journey = GtfsTestFixtures.reachabilityService(graph)
                .journey(VISITOR, request("osm:3"), "alpha:A1").orElseThrow();

        assertThat(journey.getTransfers()).isZero();
        assertThat(journey.getLegs()).extracting(JourneyLeg::getTrainName, JourneyLeg::getHeadsign)
                .containsExactly(tuple("S7", "Alpha Central"));
    }

    // Alpha Central's stop with the name of another place, as a park railway beside a main station
    @Test
    void aStopWithAnotherNameBesideAServedStationStaysItsOwn() throws IOException {
        UntimedLineData parkRailway = new UntimedLineData(List.of(
                new UntimedLineData.Stop(1, "Rose Garden", 48.2010, 16.2010),
                new UntimedLineData.Stop(2, "Boat Pond", 48.2100, 16.1000)),
                List.of(new UntimedLineData.Line("Park", null, null, null, List.of(0, 1))));
        graph = GtfsTestFixtures.loadWithUntimedLines(tempDir.resolve("park"), parkRailway, "alpha");

        assertThat(transfers("alpha:A1", NetworkMode.NETWORK)).containsOnlyKeys("alpha:A1", "alpha:A2", "alpha:A3");
        assertThat(transfers("osm:1", NetworkMode.NETWORK)).containsOnlyKeys("osm:1", "osm:2");
    }

    @Test
    void theirStationsAreFoundByNameInTheNetworkReachOnly() {
        StationSearchIndex index = new StationSearchIndex(graph);

        assertThat(index.search("fern", 10, NetworkMode.NETWORK)).extracting(Station::getId).containsExactly("osm:3");
        assertThat(index.search("fern", 10, NetworkMode.LIVE)).isEmpty();
        assertThat(index.search("fern", 10, NetworkMode.THEORETICAL)).isEmpty();
        assertThat(graph.stoppingTripCount("osm:3", NetworkMode.NETWORK)).isPositive();
        assertThat(graph.stoppingTripCount("osm:3", NetworkMode.LIVE)).isZero();
    }

    @Test
    void theFileReadsBackAndWithoutOneNothingIsAdded() throws IOException {
        Path file = tempDir.resolve("untimed-lines.json");
        LINES.write(file);
        assertThat(UntimedLineData.read(file)).isEqualTo(LINES);

        Files.writeString(file, "{");
        for (Path unusable : List.of(file, tempDir.resolve("missing.json"))) {
            LineNetwork network = new UntimedLines(unusable.toString(), GtfsTestFixtures.worldCountryLocator())
                    .joinedTo(List.copyOf(graph.getAllStations().values()), graph.timetableStore());
            assertThat(network.addedStations()).isEmpty();
            assertThat(network.tripCount()).isEqualTo(graph.timetableStore().tripCount());
        }
    }

    @Test
    void theStationsOfTheirOwnGetTheirCountry() {
        LineNetwork network = new UntimedLines(LINES, GtfsTestFixtures.worldCountryLocator())
                .joinedTo(List.copyOf(graph.getAllStations().values()), graph.timetableStore());

        assertThat(network.addedStations()).extracting(Station::getId, Station::getCountry)
                .containsExactlyInAnyOrder(tuple("osm:2", "AT"), tuple("osm:3", "AT"), tuple("osm:6", "HU"));
    }

    private Map<String, Integer> transfers(String startId, NetworkMode mode) {
        Map<String, Integer> transfers = new TreeMap<>();
        CompactResult result = mode == NetworkMode.NETWORK
                ? new NetworkReachSearch(graph).search(startId, MAX_TRANSFERS, round -> { })
                : GtfsTestFixtures.search(graph).search(new SearchOptions(startId, MAX_TRANSFERS, 0, SearchOptions.MAX_TRANSFER_WAIT_MINUTES,
                mode, SearchHorizon.FOUR_WEEKS), NativeReachabilitySearch.NO_DEADLINE, round -> { });
        result.forEachStation((id, path) -> transfers.put(id, path.transfers()));
        return transfers;
    }

    private static ShownStations shownStations() {
        return new ShownStations("alpha:A1", new JourneyLegBuilder(), NetworkMode.NETWORK);
    }

    private static SearchRequest request(String startId) {
        return new SearchRequest(startId, MAX_TRANSFERS, null, null, null, NETWORK, null);
    }
}

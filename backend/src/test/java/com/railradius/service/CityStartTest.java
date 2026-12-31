package com.railradius.service;

import com.railradius.dto.ReachableStation;
import com.railradius.dto.TimetableEnd;
import com.railradius.model.Station;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A search from a whole city (#423) on gtfs-mini's cityham feed: Cityham North, South and Harbour are one start. The
 * engine's random timetables hold such searches to a full enumeration ({@code engine/src/search/oracle.rs}).
 */
class CityStartTest {

    private static final String CITY = "city:cityham";
    private static final List<String> ITS_STATIONS = List.of("cityham:C1", "cityham:C2", "cityham:C3");
    private static final String DALE = "cityham:D1";
    private static final String ELM = "cityham:D2";
    private static final String FEN = "cityham:D3";
    private static final String GLEN = "cityham:D4";
    private static final int MAX_TRANSFERS = 3;

    @TempDir
    Path tempDir;
    private TransitGraph graph;

    @BeforeEach
    void load() throws IOException {
        graph = GtfsTestFixtures.load(tempDir, "cityham");
    }

    // Elm is 110 minutes from North and 90 from South; Fen 150 from North, on a train that calls at South
    @Test
    void aStationIsReachedFromWhicheverStationOfTheCityIsFaster() {
        assertThat(path(CITY, DALE).durationMinutes()).isEqualTo(60);
        assertThat(path(CITY, ELM).durationMinutes()).isEqualTo(90);
        assertThat(path(CITY, FEN).durationMinutes()).isEqualTo(125);
        assertThat(path("cityham:C1", FEN).durationMinutes()).isEqualTo(150);
    }

    @Test
    void aCityFindsWhatTheSearchesFromItsStationsFindTogether() {
        for (int maxTransfers = 0; maxTransfers <= MAX_TRANSFERS; maxTransfers++) {
            Map<String, Integer> together = new HashMap<>();
            for (String startId : ITS_STATIONS) {
                transfers(GtfsTestFixtures.liveResult(graph, startId, maxTransfers))
                        .forEach((stopId, transfers) -> together.merge(stopId, transfers, Math::min));
            }
            together.keySet().removeAll(ITS_STATIONS);

            Map<String, Integer> found = transfers(GtfsTestFixtures.liveResult(graph, CITY, maxTransfers));
            assertThat(found.remove(CITY)).isZero();
            assertThat(found).as("%d transfers", maxTransfers).isEqualTo(together);
        }
    }

    // A train from Dale ends at Harbour, and one from North calls at South
    @Test
    void noneOfTheCitysStationsIsReached() {
        CompactResult result = GtfsTestFixtures.liveResult(graph, CITY, MAX_TRANSFERS);

        assertThat(ITS_STATIONS).noneMatch(stopId -> result.path(stopId).isPresent());
        assertThat(result.stationCount()).isEqualTo(5);
    }

    @Test
    void aJourneyBeginsAtTheStationItsFirstTrainLeaves() {
        CompactResult result = GtfsTestFixtures.liveResult(graph, CITY, 0);

        ReachableStation elm = new JourneyLegBuilder().toReachableStation(result, ELM).orElseThrow();

        assertThat(elm.getPath()).containsExactly("cityham:C2", ELM);
        assertThat(elm.getLegs().getFirst().getFromStation()).isEqualTo("Cityham South");
    }

    // At 08:00 a train leaves North for Dale and another one South: whoever may start at either has two
    @Test
    void trainsThatLeaveTwoStationsInTheSameMinuteAreTwoDepartures() {
        assertThat(path(CITY, DALE).frequency()).isEqualTo(new Frequency(28, 56, 28));
        assertThat(path("cityham:C1", DALE).frequency()).isEqualTo(new Frequency(28, 28, 28));
    }

    // Fen's only train calls at North and at South; Glen's is caught by the 08:00 from either
    @Test
    void oneTrainIsOneDepartureFromHoweverManyStationsItCanBeCaught() {
        assertThat(path(CITY, FEN).frequency()).isEqualTo(new Frequency(28, 28, 28));
        assertThat(path(CITY, GLEN).frequency()).isEqualTo(new Frequency(28, 28, 28));
    }

    @Test
    void theNetworkReachStartsAtEveryStationToo() {
        CompactResult result = new NetworkReachSearch(graph).search(CITY, 1, round -> { });

        assertThat(transfers(result)).isEqualTo(Map.of(CITY, 0, DALE, 0, ELM, 0, FEN, 0, GLEN, 1));
        assertThat(new JourneyLegBuilder().toNetworkStation(result, ELM).orElseThrow().getPath())
                .first().isIn(ITS_STATIONS);
    }

    // The search also finds a city by a part of its name, but never for a text that names one of its stations
    @Test
    void theCityIsTheFirstResultForItsName() {
        assertThat(GtfsTestFixtures.found(graph, "Cityham")).startsWith(CITY)
                .contains("cityham:C1", "cityham:C2");
        assertThat(GtfsTestFixtures.found(graph, "cityh")).startsWith(CITY);
        assertThat(GtfsTestFixtures.found(graph, "Cityham South")).containsExactly("cityham:C2");
    }

    // Three trains stop at North and at South each, one of them the same, and one at Harbour
    @Test
    void itsConnectionsAreThoseOfAllItsStations() {
        assertThat(graph.stoppingTripCount(CITY, NetworkMode.LIVE))
                .isEqualTo(ITS_STATIONS.stream().mapToInt(id -> graph.stoppingTripCount(id, NetworkMode.LIVE)).sum())
                .isEqualTo(7);
    }

    // Of the tests' cities.txt, Ghosttown has one station that is served and Nowhere none
    @Test
    void onlyCitiesWithTwoServedStationsOrMoreAreStarts() {
        assertThat(graph.served().cities().all()).extracting(City::id).containsExactly(CITY);
        assertThat(graph.getStation("city:ghosttown")).isNull();
        assertThat(graph.cityStations(CITY).orElseThrow()).extracting(Station::getId).isEqualTo(ITS_STATIONS);
        assertThat(graph.cityStations(DALE)).isEmpty();
    }

    @Test
    void aStationWhoseIdHasChangedIsStillTheCitys() {
        CityRules rules = new CityRules(List.of(new CityRules.ListedCity("city:x", "X",
                List.of("cityham:OLD", "cityham:C2", "cityham:GONE"))));

        Cities cities = Cities.of(rules, graph.getAllStations(), graph.timetableStore(),
                Map.of("cityham:OLD", "cityham:C1"));

        assertThat(cities.all().getFirst().stations()).extracting(Station::getId)
                .containsExactly("cityham:C1", "cityham:C2");
    }

    @Test
    void theAnswersAboutAStartKnowTheCity() {
        ServedSummaries summaries = new ServedSummaries(graph, JsonMapper.builder().build(),
                () -> new StationNameLocalizer(StationNameData.EMPTY), GtfsTestFixtures.noNetworkLayout());
        String labels = summaries.stationLabels(NetworkRegions.OTHER).orElseThrow().version();

        assertThat(summaries.labelledRegion(CITY, labels)).contains(NetworkRegions.OTHER);
        assertThat(summaries.timetableEnd(CITY, NetworkMode.LIVE)).contains(new TimetableEnd());
        assertThat(summaries.timetableEnd("city:ghosttown", NetworkMode.LIVE)).isEmpty();
    }

    @Test
    void theCityIsNamedInTheInterfaceLanguage() {
        StationNameData names = new StationNameData(List.of("en"), List.of(new StationNameData.Place("Cityham", 20.0,
                10.0, true, Map.of("en", "Citytown"))), List.of());
        JsonMapper json = JsonMapper.builder().build();
        ServedSummaries summaries = new ServedSummaries(graph, json, () -> new StationNameLocalizer(names),
                GtfsTestFixtures.noNetworkLayout());

        assertThat(json.readValue(summaries.stationNames("en").json(), Map.class))
                .containsEntry(CITY, "Citytown").containsEntry("cityham:C2", "Citytown South");
    }

    private CompactResult.PathSummary path(String startId, String stationId) {
        return GtfsTestFixtures.liveResult(graph, startId, 1).path(stationId).orElseThrow();
    }

    private static Map<String, Integer> transfers(CompactResult result) {
        Map<String, Integer> transfers = new HashMap<>();
        result.forEachStation((stopId, path) -> transfers.put(stopId, path.transfers()));
        return transfers;
    }
}

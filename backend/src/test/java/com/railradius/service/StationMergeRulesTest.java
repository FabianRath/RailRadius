package com.railradius.service;

import com.railradius.dto.AppliedStationOverride;
import com.railradius.model.Station;
import com.railradius.util.StopIds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Which stops of a feed are one station and which stay apart, on gtfs-mini's xi and omicron feeds. */
class StationMergeRulesTest {

    private static final double METERS_PER_DEGREE = 111_195;
    private static final long SEED = 115;
    private static final int RANDOM_ORDERS = 200;

    @TempDir
    Path tempDir;

    @Test
    void stopsWithTheSameGermanStationNumberAreOneStation() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "xi");

        assertThat(network.stationOf("xi:de:09999:100:6:7")).isEqualTo(network.stationOf("xi:de:09999:100"));
    }

    @Test
    void stopsWithTheSameGermanStationNumberFarApartStaySeparate() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "xi");

        assertThat(network.stationOf("xi:de:09999:200:1:1")).isNotEqualTo(network.stationOf("xi:de:09999:200"));
    }

    @Test
    void sameNameWithTheWordStationIsOneStationThatKeepsItsName() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "xi");

        assertThat(network.stationOf("xi:X3")).isEqualTo(network.stationOf("xi:X4"));
        assertThat(network.getStation(network.stationOf("xi:X3")).getName()).isIn("Xi Dorf, Bahnhof", "Xi Dorf");
    }

    @Test
    void sidesAndTracksOfAStationAreOneStationNamedWithoutThem() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "xi");

        assertThat(network.stationOf("xi:X5")).isEqualTo(network.stationOf("xi:X6"));
        assertThat(network.getStation(network.stationOf("xi:X5")).getName()).isEqualTo("XI AIRPORT");
        assertThat(network.stationOf("xi:X7")).isEqualTo(network.stationOf("xi:X8"));
        assertThat(network.getStation(network.stationOf("xi:X7")).getName()).isEqualTo("Xi Mitte");
    }

    @Test
    void stopsOfOneTripAreNeverOneStation() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "xi");

        assertThat(network.stationOf("xi:X9")).isEqualTo("xi:X9");
        assertThat(network.stationOf("xi:X10")).isEqualTo("xi:X10");
    }

    // Each of omicron's two names is similar enough to both of xi's
    @Test
    void stopsAcrossFeedsMergeWithTheBestNameAndDoNotJoinTwoStopsOfOneTrip() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "xi", "omicron");

        assertThat(network.stationOf("xi:X11")).isEqualTo(network.stationOf("omicron:O2"));
        assertThat(network.stationOf("xi:X12")).isEqualTo(network.stationOf("omicron:O3"));
        assertThat(network.stationOf("xi:X11")).isNotEqualTo(network.stationOf("xi:X12"));
        assertThat(network.stations()).extracting(Station::getName).contains("Xi Alt", "Xi Alt Centro");
    }

    @Test
    void stopAbroadMergesIntoTheLocalStationOfItsNameThoughAnotherIsNearer() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "upsilon", "lambda");

        // ~500 m from lambda's L5 "Lambda Hafen Hbf", ~830 m from its L6 "Nordkreuz"
        assertThat(network.stationOf("upsilon:C5")).isEqualTo("lambda:L6");
    }

    @Test
    void stopNumberedInItsHomeCountryIsNotMergedIntoAStationAcrossTheBorder() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "upsilon", "lambda");

        // Its coordinates lie in LA, ~100 m from lambda's L4, but its number says KA, upsilon's home
        assertThat(network.stationOf("upsilon:ka:10000:1")).isEqualTo("upsilon:ka:10000:1");
    }

    @Test
    void platformListedAsAStationIsPartOfItAlsoFartherOff() throws IOException {
        assertThat(merged(List.of(
                stop("pl:1", "Zachodnia", 0), stop("pl:2", "Zachodnia (Peron 9)", 307),
                stop("pl:3", "Zachodnia", 1000))))
                .containsExactlyInAnyOrder("Zachodnia+Zachodnia (Peron 9)", "Zachodnia");
    }

    // The third feed's name is like the first's, but not like the second's, which the first is merged with before
    @Test
    void stopJoinsAStationThroughWhicheverOfItsStopsIsAlike() throws IOException {
        assertThat(merged(List.of(
                stop("a:1", "Capital Union Station", 0), stop("m:1", "Capital Union Station Local", 200),
                stop("v:1", "Union Station", 80))))
                .containsExactly("Capital Union Station+Capital Union Station Local+Union Station");
    }

    @Test
    void anotherFeedsStopDoesNotJoinTwoStopsThatOneFeedTellsApart() throws IOException {
        assertThat(merged(List.of(
                stop("de:1", "Konz", 0), stop("de:2", "Konz Mitte", 300), stop("lu:1", "Konz", 150))))
                .containsExactlyInAnyOrder("Konz+Konz", "Konz Mitte");
    }

    @Test
    void aHaltThatItsFeedNamesSoIsNotTheStationOfThePlace() throws IOException {
        assertThat(merged(List.of(
                stop("cz:1", "Paka", 0), stop("cz:2", "Paka zastávka", 240), stop("de:1", "Paka", 100))))
                .containsExactlyInAnyOrder("Paka+Paka", "Paka zastávka");
    }

    // The network lists its stations in the order of a hash map, so other IDs stand for another order
    @Test
    void theSameStopsUnderOtherIdsMergeAlike() throws IOException {
        List<Station> stops = List.of(
                stop("a:1", "Nordstadt", 0), stop("a:2", "Nordstadt", 150), stop("a:3", "Nordstadt", 310),
                stop("a:4", "Nordstadt Hafen", 420), stop("b:1", "Nordstadt Hafen Bf", 380),
                stop("b:2", "Nordstadt Hbf", 60), stop("c:1", "Nordstadt", 200), stop("c:2", "Hafen", 460),
                stop("a:5", "Nordstadt Markt Gl. 1", 900), stop("a:6", "Nordstadt Markt", 950),
                stop("b:3", "Markt Gl. 7", 1000), stop("c:3", "Markt 1", 1050));
        List<String> expected = merged(stops);
        Random random = new Random(SEED);

        for (int run = 0; run < RANDOM_ORDERS; run++) {
            assertThat(merged(withRandomIds(stops, random))).isEqualTo(expected);
        }
    }

    // #264: Zhuhai station lies outside every polygon, 8 m off Macau's outline and 283 m off China's
    @Test
    void aStationOffTheCoastTakesItsFeedsHomeCountry() {
        TestNetwork network = TestNetwork.of(at("x:guangzhou", "Guangzhou South", 22.9908, 113.2692),
                at("x:shenzhen", "Shenzhen North", 22.6096, 114.0293),
                at("x:zhuhai", "Zhuhai", 22.218096, 113.543941));

        new StationDeduplicator(GtfsTestFixtures.worldCountryLocator()).assignCountries(network.built());

        assertThat(network.built().getStation("x:zhuhai").getCountry()).isEqualTo("CN");
    }

    @Test
    void theSameNameInTwoFeedsFartherApartIsNotOneStation() throws IOException {
        assertThat(merged(List.of(stop("a:1", "Nordstadt", 0), stop("b:1", "Nordstadt", 700))))
                .containsExactly("Nordstadt", "Nordstadt");
    }

    @Test
    void aStopStaysApartFromAStationThatHoldsAnotherStopOfItsTrain() throws IOException {
        Station other = stop("a:1", "Halle", 60);
        Station first = stop("c:1", "Halle", 0);
        Station second = stop("c:2", "Halle Bahnhof", 170);
        Station next = stop("a:2", "Next", 9000);
        Station nextAfter = stop("a:3", "Next After", 18000);
        TestNetwork network = TestNetwork.of(other, first, second, next, nextAfter);
        // More trains leave the other feed's stop, so it stands for the station
        addTrain(network, "a:T1", 480, TestNetwork.ALL_OPEN, other, next);
        addTrain(network, "a:T2", 540, TestNetwork.ALL_OPEN, other, nextAfter);
        addTrain(network, "c:T", 480, TestNetwork.ALL_OPEN, first, second);

        deduplicate(network);

        assertThat(network.built().stationOf("c:1")).isEqualTo("a:1");
        assertThat(network.built().stationOf("c:2")).isEqualTo("c:2");
    }

    @Test
    void trainsSharedWithAnotherFeedDoNotJoinTwoStopsThatOneFeedTellsApart() throws IOException {
        Station konz = stop("de:1", "Konz", 0);
        Station konzMitte = stop("de:2", "Konz Mitte", 300);
        Station translated = stop("lu:1", "Conz", 100);
        Station next = stop("de:9", "Trier", 9000);
        Station nextAbroad = stop("lu:9", "Trier", 9000);
        TestNetwork network = TestNetwork.of(konz, konzMitte, translated, next, nextAbroad);
        for (int train = 0; train < 2 * SharedTrainMatcher.MIN_SHARED_TRAINS; train++) {
            Station platform = train < SharedTrainMatcher.MIN_SHARED_TRAINS ? konz : konzMitte;
            addTrain(network, "de:T" + train, 480 + train, TestNetwork.ALL_OPEN, platform, next);
            addTrain(network, "lu:T" + train, 480 + train, TestNetwork.ALL_OPEN, translated, nextAbroad);
        }

        deduplicate(network);

        assertThat(network.built().stationOf("lu:1")).isEqualTo(network.built().stationOf("de:1"));
        assertThat(network.built().stationOf("de:2")).isEqualTo("de:2");
    }

    @Test
    void aPlaceThatTrainsOnlyPassBecomesPartOfTheStationAndNotTheOtherWayRound() throws IOException {
        Station passed = stop("a:1", "Halle", 0);
        Station station = stop("a:2", "Halle", 100);
        Station next = stop("a:3", "Next", 9000);
        TestNetwork network = TestNetwork.of(passed, station, next);
        addTrain(network, "a:T1", 480, new byte[] {StopAccess.CLOSED, StopAccess.OPEN}, passed, next);
        addTrain(network, "a:T2", 540, TestNetwork.ALL_OPEN, station, next);

        deduplicate(network);

        assertThat(network.built().stationOf("a:1")).isEqualTo("a:2");
        assertThat(network.built().stationOf("a:2")).isEqualTo("a:2");
    }

    // The feed "ka" is at home in KA of borders.geojson, "la" in LA
    @Test
    void ofATrainsStopsAbroadTheNearestGoesIntoTheLocalStationAndTheOtherStaysApart() throws IOException {
        Station local = at("la:1", "Lambdastadt", 50.5, 31.5);
        Station localNext = at("la:2", "Lambda East", 50.5, 31.9);
        Station near = at("ka:1", "Gate", 50.503, 31.5);
        Station farther = at("ka:2", "Halt", 50.507, 31.5);
        Station home = at("ka:3", "Home", 50.5, 30.2);
        Station home2 = at("ka:4", "Home East", 50.5, 30.4);
        Station home3 = at("ka:5", "Home North", 50.8, 30.4);
        TestNetwork network = TestNetwork.of(local, localNext, near, farther, home, home2, home3);
        addTrain(network, "la:T", 480, TestNetwork.ALL_OPEN, local, localNext);
        addTrain(network, "ka:T", 480, TestNetwork.ALL_OPEN, home, home2, home3, near, farther);

        deduplicate(network);

        assertThat(network.built().stationOf("ka:1")).isEqualTo("la:1");
        assertThat(network.built().stationOf("ka:2")).isEqualTo("ka:2");
    }

    @Test
    void aStopAbroadIsNotPutAtAPlaceThatLocalTrainsOnlyPass() throws IOException {
        Station junction = at("la:1", "Junction", 50.5, 31.5);
        Station local = at("la:2", "Lambdastadt", 50.5, 31.51);
        Station localNext = at("la:3", "Lambda East", 50.5, 31.9);
        Station abroad = at("ka:1", "Gate", 50.501, 31.5);
        Station home = at("ka:2", "Home", 50.5, 30.2);
        Station home2 = at("ka:3", "Home East", 50.5, 30.4);
        TestNetwork network = TestNetwork.of(junction, local, localNext, abroad, home, home2);
        addTrain(network, "la:T", 480, new byte[] {StopAccess.OPEN, StopAccess.CLOSED, StopAccess.OPEN}, local,
                junction, localNext);
        addTrain(network, "ka:T", 480, TestNetwork.ALL_OPEN, home, home2, abroad);

        deduplicate(network);

        assertThat(network.built().stationOf("ka:1")).isEqualTo("la:2");
    }

    // London: the Eurostar's stop goes to the feed's "St Pancras International", which goes to "St Pancras" by hand
    @Test
    void aMergeByHandBringsAlongWhatTheRulesMergedIntoTheStop() {
        Station main = stop("gb:1", "St Pancras", 0);
        Station international = stop("gb:2", "St Pancras International", 1);
        Station eurostar = stop("es:1", "St-Pancras-International", 150);
        TestNetwork network = TestNetwork.of(main, international, eurostar);
        StationMerges merges = new StationMerges(network.built(), new StationCalls(network.built()));
        merges.mergeInto(international, eurostar);

        merges.mergeByHand(international, main);

        assertThat(List.of(main, international, eurostar)).allMatch(stop -> merges.stationOf(stop) == main);
    }

    @Test
    void stationThatAMergeByHandNamesStandsForAllThatTheRulesMerged() {
        Station rail = stop("a:1", "Halle", 0);
        Station named = stop("b:1", "Halle", 50);
        Station tunnel = stop("a:2", "Halle tief", 250);
        TestNetwork network = TestNetwork.of(rail, named, tunnel);
        StationMerges merges = new StationMerges(network.built(), new StationCalls(network.built()));
        merges.mergeInto(named, rail);

        merges.mergeByHand(tunnel, named);

        assertThat(List.of(rail, named, tunnel)).allMatch(stop -> merges.stationOf(stop) == named);
    }

    // The leg from the border point to the station would run from the station to itself
    @Test
    void aTrainPastAClosedBorderPointMergedIntoTheNextStationKeepsItsTimes() throws IOException {
        Station lastBefore = stop("de:1", "Neisse", 0);
        Station borderPoint = stop("de:2", "Zgorzelec(Gr)", 1400);
        Station firstBehind = stop("pl:1", "Zgorzelec", 1450);
        TestNetwork network = TestNetwork.of(lastBefore, borderPoint, firstBehind);
        byte closed = StopAccess.NO_BOARDING | StopAccess.NO_ALIGHTING;
        byte[] onlyPassesTheBorder = {StopAccess.OPEN, closed, StopAccess.OPEN};
        addTrain(network, "de:T1", 60, onlyPassesTheBorder, lastBefore, borderPoint, firstBehind);
        addTrain(network, "de:T2", 120, onlyPassesTheBorder, firstBehind, borderPoint, lastBefore);
        network.built().mergeStations(Map.of("de:2", "pl:1"));

        TimetableStore store = network.store(0);

        assertThat(store.arrivalSeconds(store.firstEvent(0) + 1)).isEqualTo(80 * 60);
        assertThat(store.departureSeconds(store.firstEvent(1))).isEqualTo(120 * 60);
    }

    private static List<Station> withRandomIds(List<Station> stops, Random random) {
        return stops.stream().map(stop -> withId(StopIds.of(StopIds.source(stop.getId()),
                Integer.toHexString(random.nextInt())), stop)).toList();
    }

    private static Station withId(String id, Station stop) {
        return Station.builder().id(id).name(stop.getName()).latitude(stop.getLatitude())
                .longitude(stop.getLongitude()).build();
    }

    /** A stop so many metres north of a place, in no country. */
    private static Station stop(String id, String name, int metersNorth) {
        return Station.builder().id(id).name(name).latitude(metersNorth / METERS_PER_DEGREE).longitude(70.0).build();
    }

    private static Station at(String id, String name, double latitude, double longitude) {
        return Station.builder().id(id).name(name).latitude(latitude).longitude(longitude).build();
    }

    /** A train that leaves the first of the stops at this minute and takes 10 minutes to each next one. */
    private static void addTrain(TestNetwork network, String tripId, int minute, byte[] access, Station... stops) {
        network.addTrip(tripId, Stream.of(stops).map(Station::getId).toList(), access,
                new TripInfo(null, null, null), null, DataQuality.EXACT);
        for (int leg = 0; leg < stops.length - 1; leg++) {
            network.addLeg(tripId, stops[leg].getId(), stops[leg + 1].getId(), (minute + 10 * leg) * 60,
                    (minute + 10 * leg + 10) * 60);
        }
    }

    private static void deduplicate(TestNetwork network) throws IOException {
        StationDeduplicator deduplicator = new StationDeduplicator(GtfsTestFixtures.countryLocator());
        deduplicator.assignCountries(network.built());
        deduplicator.deduplicate(network.built());
    }

    /** The stations the stops become, each as the names of its stops, sorted. */
    private static List<String> merged(List<Station> stops) throws IOException {
        TestNetwork network = new TestNetwork();
        for (Station stop : stops) {
            network.addStationIfAbsent(withId(stop.getId(), stop));
            // Each has a train of its own, to a place far from all others
            String next = stop.getId() + "-next";
            network.addStationIfAbsent(Station.builder().id(next).name(next).latitude(stop.getLatitude() + 1)
                    .longitude(80.0 + network.built().stationCount()).build());
            network.addTrip(stop.getId() + "-trip", List.of(stop.getId(), next),
                    new TripInfo(null, null, null), null, DataQuality.EXACT);
        }
        deduplicate(network);
        return stops.stream().collect(Collectors.groupingBy(stop -> network.built().stationOf(stop.getId())))
                .values().stream()
                .map(together -> together.stream().map(Station::getName).sorted().collect(Collectors.joining("+")))
                .sorted().toList();
    }

    @Test
    void mergesByHandThatFormAChainEndAtItsLastStationInEitherOrder() throws IOException {
        Station first = stop("a:1", "Uno", 0);
        Station second = stop("a:2", "Due", 10_000);
        Station third = stop("a:3", "Tre", 20_000);
        TestNetwork network = TestNetwork.of(first, second, third);
        // The later link of the chain first
        for (Station[] line : List.of(new Station[] {second, third}, new Station[] {first, second})) {
            network.built().addAppliedOverride(AppliedStationOverride.builder().stopId(line[0].getId())
                    .action("merge").mergedInto(line[1].getId()).build());
        }

        deduplicate(network);

        assertThat(List.of("a:1", "a:2")).allMatch(id -> network.built().stationOf(id).equals("a:3"));
    }
}

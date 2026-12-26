package com.railradius.service;

import com.railradius.model.Connection;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.File;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GtfsDataServiceTest {

    private static final long LATCH_TIMEOUT_SECONDS = 5;
    // The collectors that count full collections only: G1's, and Serial's on a machine too small for G1
    private static final Set<String> FULL_COLLECTORS = Set.of("G1 Old Generation", "MarkSweepCompact");
    // Every gtfs-mini feed with a zip of its own (alpha-fast-train is a variant of alpha)
    private static final String[] ALL_MINI_FEEDS = {"alpha", "beta", "delta", "epsilon", "eta", "france", "gamma",
        "germany", "iota", "kappa", "lambda", "netherlands", "omega", "poland", "sigma", "switzerland", "tau", "theta",
        "zeta"};

    @TempDir
    static Path tempDir;

    static TransitGraph gtfs;
    // The same feeds before the store is built: their trips, connections and edges
    static RailNetwork network;

    @BeforeAll
    static void loadFixture() throws Exception {
        gtfs = GtfsTestFixtures.load(tempDir.resolve("graph"), "alpha", "beta");
        network = GtfsTestFixtures.network(tempDir.resolve("network"), "alpha", "beta");
    }

    // F25: a fresh checkout starts without zips, so the feeds can be downloaded in the running app
    @Test
    void startupWithoutZipsLoadsNothingInsteadOfFailing(@TempDir Path dir) throws Exception {
        TransitGraph graph = new TransitGraph();
        GtfsDataService service = GtfsTestFixtures.dataService(dir, graph);
        ReflectionTestUtils.setField(service, "gtfsDirectory", new GtfsDirectory(dir.resolve("missing").toString()));
        ReflectionTestUtils.setField(service, "autoLoadFromFiles", true);

        service.initialize();

        assertThat(graph.stationCount()).isZero();
        assertThat(service.getCacheStats()).containsEntry("dataLoaded", false);
    }

    // S21: the binary cache is all a start needs; with it, the zips are not read
    @Test
    void aLoadFromTheZipsWritesTheBinaryCacheTheNextStartReads(@TempDir Path dir) throws Exception {
        TransitGraph parsed = new TransitGraph();
        GtfsTestFixtures.dataService(dir, parsed, "alpha", "beta").loadFromFiles();
        assertThat(dir.resolve("gtfs-store.bin")).exists();

        TransitGraph fromBinary = new TransitGraph();
        GtfsDataService service = GtfsTestFixtures.dataService(dir, fromBinary);
        ReflectionTestUtils.setField(service, "gtfsDirectory", new GtfsDirectory(dir.resolve("missing").toString()));
        service.initialize();

        assertThat(fromBinary.getAllStations()).isEqualTo(parsed.getAllStations());
        assertThat(service.getCacheStats()).containsEntry("dataLoaded", true)
                .containsEntry("connectionCount", parsed.edgeCount());
    }

    // #17: the graph a reload replaces is served until the new one is built, and stays if the reload fails
    @Test
    void aFailedReloadKeepsServingTheGraphFromBefore(@TempDir Path dir) throws Exception {
        TransitGraph graph = new TransitGraph();
        GtfsDataService service = GtfsTestFixtures.dataService(dir, graph, "alpha");
        service.loadFromFiles();
        Files.delete(dir.resolve("gtfs").resolve("gtfs_alpha.zip"));

        assertThatThrownBy(service::loadFromFiles).isInstanceOf(IllegalStateException.class);

        assertThat(graph.getStation("alpha:A1")).isNotNull();
        assertThat(graph.isDataLoaded()).isTrue();
        assertThat(service.getCacheStats()).containsEntry("dataLoaded", true);
    }

    @Test
    void aStoreTheSearchCantTakeIsNeitherServedNorWritten(@TempDir Path dir) throws Exception {
        TransitGraph graph = new TransitGraph();
        GtfsDataService service = GtfsTestFixtures.dataService(dir, graph, "alpha");
        service.loadFromFiles();
        ServedGraph before = graph.served();
        byte[] written = Files.readAllBytes(dir.resolve("gtfs-store.bin"));
        GtfsTestFixtures.zipFeed("beta", dir.resolve("gtfs").resolve("gtfs_beta.zip"));
        ReflectionTestUtils.setField(ReflectionTestUtils.getField(service, "storeBuilder"), "searchLimits",
                new SearchLimits((NativeEngine) null) {
                    @Override
                    void check(TimetableStore store, int todayEpochDay) {
                        throw new IllegalStateException("too much");
                    }
                });

        assertThatThrownBy(service::loadFromFiles).hasMessage("too much");

        assertThat(graph.served()).isSameAs(before);
        assertThat(Files.readAllBytes(dir.resolve("gtfs-store.bin"))).isEqualTo(written);
        assertThat(dir.resolve("gtfs-store.bin.part")).doesNotExist();
    }

    // #20: each reload builds a whole graph, so two at once would double the peak memory and mix their progress
    @Test
    void aReloadWhileAnotherRunsIsTurnedAwayWithoutBuilding(@TempDir Path dir) throws Exception {
        CountDownLatch parsing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        GtfsLoadProgress progress = new GtfsLoadProgress() {
            @Override
            void feedsFound(File[] zipFiles) {
                super.feedsFound(zipFiles);
                parsing.countDown();
                awaitQuietly(release);
            }
        };
        TransitGraph graph = new TransitGraph();
        GtfsDataService service = GtfsTestFixtures.dataService(dir, graph, progress, "alpha");
        FutureTask<Void> first = new FutureTask<>(service::loadFromFiles, null);
        Thread.ofVirtual().start(first);
        assertThat(parsing.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();

        assertThatThrownBy(service::loadFromFiles).isInstanceOfSatisfying(GtfsLoadRunning.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(service.getLoadStatus().getPhase()).as("the running load's progress").isEqualTo("PARSING");

        release.countDown();
        first.get(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertThat(graph.getStation("alpha:A1")).isNotNull();
        service.loadFromFiles();
        assertThat(service.getLoadStatus().getPhase()).as("a reload after it").isEqualTo("DONE");
    }

    // #137: feeds are parsed side by side but added in file-name order, so the store is the same as one feed at a time
    @Test
    void aLoadParsingSeveralFeedsAtOnceWritesTheSameStoreAsOneParsingThemInTurn(@TempDir Path dir) throws Exception {
        GtfsTestFixtures.dataService(dir, new TransitGraph(), Runnable::run, ALL_MINI_FEEDS).loadFromFiles();
        Path inTurn = Files.copy(dir.resolve("gtfs-store.bin"), dir.resolve("in-turn.bin"));

        // One thread per feed, so they finish in any order; no folders: the same zips as above are loaded
        try (ExecutorService eachFeedAtOnce = Executors.newFixedThreadPool(ALL_MINI_FEEDS.length)) {
            GtfsTestFixtures.dataService(dir, new TransitGraph(), eachFeedAtOnce).loadFromFiles();
        }

        assertThat(dir.resolve("gtfs-store.bin")).hasSameBinaryContentAs(inTurn);
    }

    @Test
    void stopIdsArePrefixedWithFeedSource() {
        assertThat(gtfs.getStation("alpha:A1").getName()).isEqualTo("Alpha Central");
        assertThat(gtfs.getStation("beta:B2").getName()).isEqualTo("Beta City");
    }

    @Test
    void feedFilesStartingWithAByteOrderMarkAreParsed() {
        // every beta file starts with a UTF-8 BOM
        assertThat(TestNetwork.neighbors(network, "beta:B1")).containsExactly("beta:B2");
        assertThat(TestNetwork.stopsOnTrip(network, "beta:U1")).containsExactly("beta:B1", "beta:B2");
    }

    // B35: the ÖBB zip keeps its files in a folder GTFS_Fahrplan_2026/
    @Test
    void feedWithItsFilesInAFolderIsLoaded(@TempDir Path dir) throws Exception {
        // zeta's days are in early 2026: from a later today, its trips would be dropped as past (#45)
        TransitGraph graph = TransitGraph.withToday(GtfsTestFixtures.TODAY);
        GtfsDataService service = GtfsTestFixtures.dataService(dir, graph, "zeta");
        GtfsTestFixtures.zipFeedInFolder("zeta", dir.resolve("gtfs").resolve("gtfs_zeta.zip"), "zeta_feed");

        service.loadFromFiles();

        assertThat(graph.getStation("zeta:Z1").getName()).isEqualTo("Zeta Start");
        assertThat(GtfsTestFixtures.tripInfo(graph.served(), "zeta:ZT1")).isPresent();
    }

    // B6
    // F16: rules from train-categories.txt
    @Test
    void bareTrainNumbersGetTheCategoryOfTheirRouteType(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "germany");

        assertThat(trainNumber(graph, "germany:GT1")).isEqualTo("ICE 2310");
        assertThat(trainNumber(graph, "germany:GT2")).isEqualTo("IC 2214");
        assertThat(trainNumber(graph, "germany:GT3")).isEqualTo("ECE 9");
        assertThat(trainNumber(graph, "germany:GT4")).isEqualTo("4711");
    }

    // F15: columns from train-category-columns.txt
    @Test
    void trainNumbersGetTheCategoryFromTheFeedsCategoryColumn(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "netherlands", "poland");

        assertThat(trainNumber(graph, "netherlands:NT1")).isEqualTo("Intercity 2835");
        assertThat(trainNumber(graph, "netherlands:NT2")).isEqualTo("5512");
        assertThat(trainNumber(graph, "poland:PT1")).isEqualTo("IC 1900/1 Zosia");
        // poland's trip_long_name names the route, not a category, and is not configured for it
        assertThat(trainNumber(graph, "poland:PT2")).isEqualTo("Os 50324");
    }

    @Test
    void suburbanRailwayTripsAreLoaded(@TempDir Path dir) throws Exception {
        RailNetwork epsilon = GtfsTestFixtures.network(dir, "epsilon");

        assertThat(TestNetwork.stopsOnTrip(epsilon, "epsilon:S1")).containsExactly("epsilon:E4", "epsilon:E7");
        assertThat(epsilon.getStation("epsilon:E7")).isNotNull();
    }

    @Test
    void trainsThatRunOnFewerThanEightDaysAreNotLoaded(@TempDir Path dir) throws Exception {
        RailNetwork eta = GtfsTestFixtures.network(dir, "eta");

        assertThat(TestNetwork.tripIds(eta)).doesNotContain("eta:HT5");
        assertThat(eta.getStation("eta:H4")).isNull();
        assertThat(TestNetwork.tripIds(eta)).contains("eta:HT2");
    }

    @Test
    void daysOfATrainSplitIntoSeveralTripsAreCountedTogether(@TempDir Path dir) throws Exception {
        RailNetwork eta = GtfsTestFixtures.network(dir, "eta");

        assertThat(TestNetwork.tripIds(eta)).contains("eta:HT6");
        assertThat(TestNetwork.tripIds(eta)).contains("eta:HT7");
    }

    @Test
    void trainsWithoutNumberThatRunOnFewerThanEightDaysAreNotLoaded(@TempDir Path dir) throws Exception {
        RailNetwork eta = GtfsTestFixtures.network(dir, "eta");

        assertThat(TestNetwork.tripIds(eta)).doesNotContain("eta:HT8");
        assertThat(eta.getStation("eta:H6")).isNull();
    }

    // B33: HT11 has the number of the daily HT1 but leaves at another time on 2 days
    @Test
    void rareTimingVariantOfARegularTrainIsNotLoaded(@TempDir Path dir) throws Exception {
        RailNetwork eta = GtfsTestFixtures.network(dir, "eta");

        assertThat(TestNetwork.tripIds(eta)).doesNotContain("eta:HT11");
        assertThat(TestNetwork.tripIds(eta)).contains("eta:HT1");
    }

    // B32: without a number, trips of one route leaving the same stop at the same time are one train
    @Test
    void tripsWithoutNumberLeavingTogetherAreCountedAsOneTrain(@TempDir Path dir) throws Exception {
        RailNetwork eta = GtfsTestFixtures.network(dir, "eta");

        assertThat(TestNetwork.tripIds(eta)).contains("eta:HT9");
        assertThat(TestNetwork.tripIds(eta)).contains("eta:HT10");
    }

    @Test
    void tripsStayWholeWhenStopTimesAreReadInSmallBatches(@TempDir Path dir) throws Exception {
        RailNetwork alpha = GtfsTestFixtures.network(dir, 1, "alpha");

        assertThat(TestNetwork.stopsOnTrip(alpha, "alpha:T1")).containsExactly("alpha:A1", "alpha:A2", "alpha:A3");
        assertThat(connection(alpha, "alpha:A2", "alpha:A3", "alpha:T1")).isPresent();
    }

    @Test
    void interleavedStopTimesRowsSwitchOffBatching(@TempDir Path dir) throws Exception {
        RailNetwork beta = GtfsTestFixtures.network(dir, 2, "beta");

        assertThat(TestNetwork.stopsOnTrip(beta, "beta:U1")).containsExactly("beta:B1", "beta:B2");
        assertThat(TestNetwork.stopsOnTrip(beta, "beta:U2")).containsExactly("beta:B1", "beta:B2");
        assertThat(TestNetwork.connections(beta, "beta:B1", "beta:B2")).hasSize(3);
    }

    @Test
    void rowsOfATripAlreadyHandedToTheGraphAreDropped(@TempDir Path dir) throws Exception {
        // U1 is flushed with one stop before its second row turns up, so it never becomes a trip
        RailNetwork beta = GtfsTestFixtures.network(dir, 1, "beta");

        assertThat(TestNetwork.stopsOnTrip(beta, "beta:U1")).isEmpty();
        assertThat(TestNetwork.stopsOnTrip(beta, "beta:U2")).containsExactly("beta:B1", "beta:B2");
        assertThat(connection(beta, "beta:B1", "beta:B2", "beta:U1")).isEmpty();
    }

    @Test
    void nonRailRoutesProduceNoEdges() {
        assertThat(TestNetwork.neighbors(network, "alpha:A1")).doesNotContain("alpha:A9");
        assertThat(TestNetwork.neighbors(network, "alpha:A9")).isEmpty();
    }

    @Test
    void onlyStopsServedByRailTripsBecomeStations() {
        assertThat(gtfs.getStation("alpha:A1")).isNotNull();
        assertThat(gtfs.getStation("alpha:A9")).as("bus-only stop").isNull();
        assertThat(gtfs.getStation("alpha:AP")).as("unserved parent station").isNull();
        assertThat(gtfs.getStation("alpha:AE")).as("entrance").isNull();
    }

    @Test
    void sameNameNearbyStopsWithinFeedAreMerged() {
        // T1 serves A2b, which is merged into A2 (same name, ~50 m apart)
        assertThat(TestNetwork.neighbors(network, "alpha:A1")).contains("alpha:A2");
        assertThat(gtfs.getStation("alpha:A2b")).isNull();
    }

    @Test
    void platformFarFromItsParentStationIsMergedIntoIt() {
        // T1 departs from platform A5, ~390 m from its parent_station A1: beyond every distance-based merge
        assertThat(gtfs.getStation("alpha:A5")).isNull();
        assertThat(TestNetwork.neighbors(network, "alpha:A1")).contains("alpha:A2");
    }

    @Test
    void similarNearbyStationsAcrossFeedsAreMerged() {
        // "Border Town" (alpha, no outgoing edges) merges into "Border Town Station" (beta)
        assertThat(gtfs.getStation("alpha:A3")).isNull();
        assertThat(TestNetwork.neighbors(network, "alpha:A2")).containsExactly("beta:B1");
        assertThat(TestNetwork.neighbors(network, "beta:B1")).containsExactly("beta:B2");
        assertThat(TestNetwork.stopsOnTrip(network, "alpha:T1"))
                .containsExactly("alpha:A1", "alpha:A2", "beta:B1");
    }

    // B28
    @Test
    void crossFeedNamesThatDifferOnlyInAccentsAreMerged(@TempDir Path dir) throws Exception {
        // gamma's G8 "Séta Halt" and delta's D7 "Seta Halt" are ~110 m apart and share no train
        TransitGraph graph = GtfsTestFixtures.load(dir, "gamma", "delta");

        assertThat(Stream.of("gamma:G8", "delta:D7").filter(id -> graph.getStation(id) != null)).hasSize(1);
    }

    // B29
    @Test
    void crossFeedStationWhoseNameIsPartOfTheOtherIsMergedWhenVeryNear(@TempDir Path dir) throws Exception {
        // gamma's G9 "Lake" and delta's D8 "Lake Upper Pier Road" are ~55 m apart and share no train
        TransitGraph graph = GtfsTestFixtures.load(dir, "gamma", "delta");

        assertThat(Stream.of("gamma:G9", "delta:D8").filter(id -> graph.getStation(id) != null)).hasSize(1);
    }

    @Test
    void crossFeedStationWhoseNameIsPartOfTheOtherStaysSeparateBeyond100Metres(@TempDir Path dir) throws Exception {
        // gamma's G10 "Hill" and delta's D9 "Hill Upper Park Road" are ~130 m apart
        TransitGraph graph = GtfsTestFixtures.load(dir, "gamma", "delta");

        assertThat(graph.getStation("gamma:G10")).isNotNull();
        assertThat(graph.getStation("delta:D9")).isNotNull();
    }

    @Test
    void chainedMergesEndAtTheLastStation(@TempDir Path dir) throws Exception {
        // G2 merges into GX within gamma, then GX merges into delta's D1 across the border
        RailNetwork merged = GtfsTestFixtures.network(dir, "gamma", "delta");

        assertThat(merged.getStation("gamma:GX")).isNull();
        assertThat(merged.getStation("gamma:G2")).isNull();
        assertThat(TestNetwork.tripIds(merged)).allSatisfy(tripId ->
                assertThat(TestNetwork.stopsOnTrip(merged, tripId)).doesNotContain("gamma:GX"));
        assertThat(TestNetwork.stopsOnTrip(merged, "gamma:V1")).containsExactly("gamma:G3", "delta:D1", "gamma:G4");
        assertThat(TestNetwork.stopsOnTrip(merged, "gamma:V2")).containsExactly("gamma:G3", "delta:D1");
        assertThat(connection(merged, "gamma:G3", "delta:D1", "gamma:V2")).isPresent();
        assertThat(TestNetwork.neighbors(merged, "gamma:G3")).containsExactly("delta:D1");
    }

    // B22
    @Test
    void crossFeedStationsSharingTrainsAreMergedWhateverTheirNames(@TempDir Path dir) throws Exception {
        // "Gamma Border" and "Delta Grens" are ~330 m apart; three trains leave both at the same minute for Twin Halt
        RailNetwork merged = GtfsTestFixtures.network(dir, "gamma", "delta");

        assertThat(Stream.of("gamma:G5", "delta:D4").filter(id -> merged.getStation(id) != null)).hasSize(1);
        assertThat(TestNetwork.stopsOnTrip(merged, "gamma:V3").getFirst())
                .isEqualTo(TestNetwork.stopsOnTrip(merged, "delta:W3").getFirst());
    }

    @Test
    void crossFeedStationsSharingOnlyTwoTrainsStaySeparate(@TempDir Path dir) throws Exception {
        // "Gamma Sidings" and "Delta Yard" are ~330 m apart; two of their three trains to Twin Halt leave at the same
        // minute, which can be chance
        TransitGraph graph = GtfsTestFixtures.load(dir, "gamma", "delta");

        assertThat(graph.getStation("gamma:G6")).isNotNull();
        assertThat(graph.getStation("delta:D5")).isNotNull();
    }

    // B22
    @Test
    void stopsAbroadAreMergedIntoTheNearestLocalStation(@TempDir Path dir) throws Exception {
        // kappa's K3 "Lambda Gate" lies in lambda's country, ~700 m from lambda's L1 "Lambdastadt Ost"
        RailNetwork merged = GtfsTestFixtures.network(dir, "kappa", "lambda");

        assertThat(merged.getStation("kappa:K3")).isNull();
        assertThat(TestNetwork.stopsOnTrip(merged, "kappa:KT1")).containsExactly("kappa:K1", "kappa:K2", "lambda:L1");
    }

    @Test
    void stopsAbroadWithoutALocalStationNearbyStay(@TempDir Path dir) throws Exception {
        // kappa's K4 "Lambda Field" lies in lambda's country, but ~2 km from lambda's nearest station, L4 "Lambda
        // Field Ost", whose name is only similar
        TransitGraph graph = GtfsTestFixtures.load(dir, "kappa", "lambda");

        assertThat(graph.getStation("kappa:K4")).isNotNull();
        assertThat(graph.getStation("kappa:K2")).as("stop at home").isNotNull();
    }

    // #77
    @Test
    void platformsOfOneStationListedAsStopsOfTheirOwnBecomeOneStationWithoutThePlatformInItsName(@TempDir Path dir)
            throws Exception {
        // lambda's L7 "Lambdaheim Station (Platform 1)", L8 "(Platform 2)" and L10 "Lambdaheim Station", ~20 m apart,
        // have no parent station
        RailNetwork merged = GtfsTestFixtures.network(dir, "kappa", "lambda");

        String arrival = TestNetwork.stopsOnTrip(merged, "lambda:LT4").getLast();
        assertThat(TestNetwork.stopsOnTrip(merged, "lambda:LT5").getFirst()).isEqualTo(arrival);
        assertThat(TestNetwork.stopsOnTrip(merged, "lambda:LT6").getFirst()).isEqualTo(arrival);
        assertThat(merged.getStation(arrival).getName()).isEqualTo("Lambdaheim Station");
    }

    // #78
    @Test
    void aStopAbroadAlreadyMergedWithItsLocalStationIsNotSnappedIntoAnother(@TempDir Path dir) throws Exception {
        // kappa's K8 "Lambda Hafen" lies in lambda's country and merges by name with lambda's L5 "Lambda Hafen Hbf",
        // ~35 m away; lambda's L6 "Nordkreuz", ~330 m away, is another station
        RailNetwork merged = GtfsTestFixtures.network(dir, "kappa", "lambda");

        assertThat(merged.getStation("kappa:K8")).isNotNull();
        assertThat(merged.getStation("lambda:L5")).isNull();
        assertThat(TestNetwork.stopsOnTrip(merged, "lambda:LT3")).containsExactly("kappa:K8", "lambda:L6");
    }

    // B30
    @Test
    void stopsAbroadAreMergedIntoALocalStationOfTheSameNameAFewKilometresAway(@TempDir Path dir) throws Exception {
        // kappa's K6 "Lambda Dorf (LA)" lies in lambda's country, ~2 km from lambda's L3 "Lambda Dorf"
        RailNetwork merged = GtfsTestFixtures.network(dir, "kappa", "lambda");

        assertThat(merged.getStation("kappa:K6")).isNull();
        assertThat(TestNetwork.stopsOnTrip(merged, "kappa:KT3")).containsExactly("kappa:K7", "lambda:L3");
    }

    // B30
    @Test
    void stationsWithTheSameStationCodeMergeThoughOverAKilometreApart(@TempDir Path dir) throws Exception {
        // UIC 8714621 in both feeds, the Swiss feed's stop ~1.1 km off
        RailNetwork merged = GtfsTestFixtures.network(dir, "france", "switzerland");

        assertThat(merged.getStation("switzerland:8714621")).isNull();
        assertThat(TestNetwork.stopsOnTrip(merged, "switzerland:ST1"))
                .containsExactly("switzerland:8500010", "france:StopArea:OCE87146217");
    }

    @Test
    void stationsWithTheSameStationCodeFarApartStaySeparate(@TempDir Path dir) throws Exception {
        // UIC 8799999 in both feeds, ~11 km apart
        TransitGraph graph = GtfsTestFixtures.load(dir, "france", "switzerland");

        assertThat(graph.getStation("switzerland:8799999")).isNotNull();
        assertThat(graph.getStation("france:StopArea:OCE87999995")).isNotNull();
    }

    @Test
    void stationsCarryTheCountryTheirCoordinatesLieIn(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "kappa", "lambda");

        assertThat(graph.getStation("kappa:K1").getCountry()).isEqualTo("KA");
        assertThat(graph.getStation("kappa:K4").getCountry()).as("stop abroad, not snapped").isEqualTo("LA");
        assertThat(graph.getStation("lambda:L1").getCountry()).isEqualTo("LA");
        assertThat(gtfs.getStation("alpha:A1").getCountry()).as("outside every border").isNull();
    }

    @Test
    void connectionsStoreTimesAsSecondsSinceMidnight() {
        var conn = connection(network, "alpha:A1", "alpha:A2", "alpha:T1").orElseThrow();
        assertThat(conn.getDepartureTimeSeconds()).isEqualTo(8 * 3600);
        assertThat(conn.getArrivalTimeSeconds()).isEqualTo(8 * 3600 + 30 * 60);
        assertThat(conn.getRouteName()).isEqualTo("RE1");
    }

    @Test
    void translatedNamesOfAMergedStationMoveToTheSurvivingStation() {
        // alpha's A3 "Border Town", merged into B1, adds its own name (#78)
        assertThat(gtfs.getTranslatedNames("beta:B1")).containsExactlyInAnyOrder("Grenzstadt", "Border Town");
        assertThat(gtfs.getTranslatedNames("alpha:A3")).isEmpty();
    }

    @Test
    void translationsEqualToTheStationNameAreDropped(@TempDir Path dir) throws Exception {
        assertThat(GtfsTestFixtures.load(dir, "omega").getTranslatedNames("omega:O1"))
                .containsExactly("Cologne Main Station");
    }

    @Test
    void aNonLatinStopShowsItsEnglishNameAndKeepsItsOwnAsATranslation(@TempDir Path dir) throws Exception {
        TransitGraph omega = GtfsTestFixtures.load(dir, "omega");

        assertThat(omega.getStation("omega:O4").getName()).isEqualTo("Skopje");
        assertThat(omega.getTranslatedNames("omega:O4")).containsExactly("Скопје");
    }

    @Test
    void aNonLatinStopWithoutAnEnglishNameKeepsItsOwn(@TempDir Path dir) throws Exception {
        TransitGraph omega = GtfsTestFixtures.load(dir, "omega");

        assertThat(omega.getStation("omega:O5").getName()).isEqualTo("北京南");
        assertThat(omega.getTranslatedNames("omega:O5")).containsExactly("Beijingnan");
    }

    @Test
    void aLatinStopKeepsItsNameDespiteAnEnglishTranslation(@TempDir Path dir) throws Exception {
        assertThat(GtfsTestFixtures.load(dir, "omega").getStation("omega:O1").getName()).isEqualTo("Köln Hbf");
    }

    @Test
    void aLoadFromTheZipsEndsWithAFullCollection(@TempDir Path dir) throws Exception {
        GtfsDataService service = GtfsTestFixtures.collectingDataService(dir, new TransitGraph(), "alpha");
        long before = fullCollections();

        service.loadFromFiles();

        assertThat(fullCollections()).isGreaterThan(before);
    }

    @Test
    void parsedTripsShareTheStationsIdStrings() {
        for (String tripId : TestNetwork.tripIds(network)) {
            for (String stopId : TestNetwork.stopsOnTrip(network, tripId)) {
                assertThat(stopId).isSameAs(network.getStation(stopId).getId());
            }
        }
    }

    @Test
    void tripsOfAFeedWithoutCalendarRunEveryDay() {
        assertThat(TestNetwork.serviceDays(network, "alpha:T1")).isSameAs(ServiceDays.EVERY_DAY);
    }

    private static long fullCollections() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
                .filter(collector -> FULL_COLLECTORS.contains(collector.getName()))
                .mapToLong(GarbageCollectorMXBean::getCollectionCount).sum();
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String trainNumber(TransitGraph graph, String tripId) {
        return GtfsTestFixtures.tripInfo(graph.served(), tripId).orElseThrow().trainNumber();
    }

    private static Optional<Connection> connection(RailNetwork network, String fromId, String toId, String tripId) {
        return TestNetwork.connections(network, fromId, toId).stream()
                .filter(c -> c.getTripId().equals(tripId)).findFirst();
    }
}

package com.railradius.service;

import com.railradius.dto.JourneyLeg;
import com.railradius.dto.ReachableStation;
import com.railradius.dto.ReachableStationSummary;
import com.railradius.dto.RunningDays;
import com.railradius.service.SearchRequestValidator.SearchRequest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.railradius.service.GtfsTestFixtures.VISITOR;
import static com.railradius.service.GtfsTestFixtures.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/** Which journeys a search finds. */
class ReachabilityServiceTest {

    private static final int FRIDAY = 5;
    // More transfers than any fixture journey takes
    private static final int MAX_TRANSFERS_ANYWHERE = 5;
    private static final List<Integer> MONDAY_TO_FRIDAY = List.of(1, 2, 3, 4, FRIDAY);
    private static final List<Integer> EVERY_WEEKDAY = List.of(1, 2, 3, 4, FRIDAY, 6, 7);
    // zeta's first day: the 4 weeks the search looks ahead from it hold every weekday 4 times, enough for a pattern
    private static final LocalDate ZETA_FIRST_DAY = LocalDate.of(2026, 1, 5);

    @TempDir
    static Path tempDir;

    static TransitGraph gtfs;

    private static final Map<String, TransitGraph> GRAPHS = new HashMap<>();

    @BeforeAll
    static void loadFixture() throws Exception {
        gtfs = shared("alpha", "beta");
    }

    // No search changes a graph, so each feed set is loaded once; a test that edits feeds or sets the day loads its own
    private static TransitGraph shared(String... feeds) throws Exception {
        String key = String.join("+", feeds);
        TransitGraph graph = GRAPHS.get(key);
        if (graph == null) {
            graph = GtfsTestFixtures.load(tempDir.resolve(key), feeds);
            GRAPHS.put(key, graph);
        }
        return graph;
    }

    @Test
    void zeroTransfersOnlyReachesStationsOnDirectTrips() {
        Search search = query(gtfs, "alpha:A1", 0, 0, 180);

        assertThat(find(search, "alpha:A2")).isPresent();
        assertThat(find(search, "beta:B1")).get()
                .extracting(ReachableStation::getTransfers).isEqualTo(0);
        assertThat(find(search, "beta:B2")).isEmpty();
    }

    @Test
    void anUnknownStartOrAJourneyLimitOutOfRangeIsRefused() {
        SearchRequestValidator validator = new SearchRequestValidator(gtfs);

        assertThat(validator.validate(request("alpha:A1", 0, 0, 180, 0.5)).maxJourneyMins()).isEqualTo(30);
        assertThat(validator.validate(request("alpha:A1", 0, 0, 180, 24.0)).maxJourneyMins()).isEqualTo(24 * 60);
        for (double hours : new double[] {0.49, 24.5, Double.NaN}) {
            assertThatThrownBy(() -> validator.validate(request("alpha:A1", 0, 0, 180, hours)))
                    .isInstanceOf(SearchRefusal.class).hasMessageContaining("between 0.5 and 24 hours");
        }
        assertThatThrownBy(() -> validator.validate(request("alpha:nowhere", 0, 0, 180, null)))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("Unknown station");
    }

    @Test
    void oneTransferReachesStationBehindTheBorder() {
        ReachableStation b2 = borderJourney();

        assertThat(b2.getTransfers()).isEqualTo(1);
        assertThat(b2.getTotalDurationMinutes()).isEqualTo(120); // 60 ride + 20 wait + 40 ride
        assertThat(b2.getPathNames())
                .containsExactly("Alpha Central", "Alpha North", "Border Town Station", "Beta City");
    }

    @Test
    void legsMergeSegmentsOfTheSameTripAndInsertTransfers() {
        ReachableStation b2 = borderJourney();

        assertThat(b2.getLegs()).extracting(JourneyLeg::getType)
                .containsExactly("TRAIN", "TRANSFER", "TRAIN");
        JourneyLeg first = b2.getLegs().get(0);
        assertThat(first.getTrainName()).isEqualTo("RE1");
        assertThat(first.getDepartureTime()).isEqualTo("08:00:00");
        assertThat(first.getArrivalTime()).isEqualTo("09:00:00");
        assertThat(b2.getLegs().get(1).getDurationMinutes()).isEqualTo(20);
        assertThat(b2.getLegs().get(2).getTrainName()).isEqualTo("IC5");
    }

    @Test
    void trainLegsCarryTrainNumberHeadsignAndOperator() {
        ReachableStation b2 = borderJourney();

        // alpha's routes name no agency, so its only agency is the operator
        JourneyLeg t1 = b2.getLegs().get(0);
        assertThat(t1.getTrainNumber()).isEqualTo("RE 4711");
        assertThat(t1.getHeadsign()).isEqualTo("Border Town");
        assertThat(t1.getOperator()).isEqualTo("Alpha Rail");
        // U1's trip_short_name is "000123"
        JourneyLeg u1 = b2.getLegs().get(2);
        assertThat(u1.getTrainNumber()).isEqualTo("123");
        assertThat(u1.getOperator()).isEqualTo("Beta Rail");
        assertThat(b2.getLegs().get(1).getTrainNumber()).isNull();
    }

    @Test
    void legsShowTheNameOfAStationMergedAcrossFeeds() {
        // T1 ends at alpha:A3, which was merged into beta:B1 "Border Town Station"
        ReachableStation b2 = borderJourney();

        assertThat(b2.getLegs().get(0).getToStation()).isEqualTo("Border Town Station");
        assertThat(b2.getLegs().get(1).getFromStation()).isEqualTo("Border Town Station");
    }

    @Test
    void legsCarryTheStopIdsOfTheirPathStations() {
        // T1 runs A1 → A2 → A3 (merged into beta:B1), U1 continues to B2
        ReachableStation b2 = borderJourney();

        assertThat(b2.getPath()).containsExactly("alpha:A1", "alpha:A2", "beta:B1", "beta:B2");
        assertThat(b2.getLegs()).extracting(JourneyLeg::getFromStopId)
                .containsExactly("alpha:A1", "beta:B1", "beta:B1");
        assertThat(b2.getLegs()).extracting(JourneyLeg::getToStopId)
                .containsExactly("beta:B1", "beta:B1", "beta:B2");
        assertThat(b2.getLegs()).extracting(JourneyLeg::getToPathIndex).containsExactly(2, null, 3);
    }

    // #242: pi's times are on Brussels time, rho's on London time, an hour behind
    @Test
    void transferBetweenFeedsInDifferentTimeZonesWaitsByOneClock() throws Exception {
        TransitGraph graph = shared("pi", "rho");
        ReachableStation cambridge = find(query(graph, "pi:PB", 1, 0, 180), "rho:RC").orElseThrow();

        // PT1 arrives 08:00 Brussels time, 07:00 in London: RT1 (06:50) has left, RT2 (07:20) leaves 20 min later
        assertThat(cambridge.getLegs())
                .extracting(JourneyLeg::getDepartureTime, JourneyLeg::getArrivalTime, JourneyLeg::getDurationMinutes)
                .containsExactly(tuple("06:00:00", "07:00:00", 120), tuple(null, null, 20),
                        tuple("07:20:00", "08:00:00", 40));
        assertThat(cambridge.getTotalDurationMinutes()).isEqualTo(180);
    }

    @Test
    void stationsOfAFeedInUtcShowTheTimeOfTheirNeighbours() throws Exception {
        TransitGraph graph = shared("pi", "utcstops");
        ReachableStation namur = find(query(graph, "utcstops:YG", 0, 0, 180), "utcstops:YN").orElseThrow();

        // YT1 runs from 05:00 to 06:10 UTC, an hour behind Brussels in winter
        assertThat(namur.getLegs())
                .extracting(JourneyLeg::getDepartureTime, JourneyLeg::getArrivalTime, JourneyLeg::getDurationMinutes)
                .containsExactly(tuple("06:00:00", "07:10:00", 70));
    }

    // #257: the test feed in America is a network of its own, far from Europe's
    @Test
    void searchesNeverCrossBetweenEuropeAndAmerica() throws Exception {
        TransitGraph graph = shared("alpha", "beta", "testamerica");

        assertThat(reachedStations(graph, "testamerica:AM1")).isNotEmpty()
                .allMatch(stopId -> stopId.startsWith("testamerica:"));
        assertThat(reachedStations(graph, "alpha:A1")).isNotEmpty()
                .noneMatch(stopId -> stopId.startsWith("testamerica:"));
    }

    private static List<String> reachedStations(TransitGraph graph, String start) {
        List<String> reached = new ArrayList<>();
        GtfsTestFixtures.liveResult(graph, start, MAX_TRANSFERS_ANYWHERE)
                .forEachStation((stopId, path) -> reached.add(stopId));
        return reached;
    }

    @Test
    void stationAndLegsCarryTheCountries() throws Exception {
        // KT1 runs from K1 in KA to L1 in LA (K3 was snapped into it), then LT1 continues to L2
        TransitGraph graph = shared("kappa", "lambda");
        ReachableStation l2 = find(query(graph, "kappa:K1", 1, 0, 180), "lambda:L2").orElseThrow();

        assertThat(l2.getCountry()).isEqualTo("LA");
        assertThat(l2.getLegs()).extracting(JourneyLeg::getFromCountry).containsExactly("KA", "LA", "LA");
        assertThat(l2.getLegs()).extracting(JourneyLeg::getToCountry).containsExactly("LA", "LA", "LA");
    }

    @Test
    void transferShorterThanMinimumIsRejected() {
        // Only feasible transfer at the border is 20 min
        assertThat(find(query(gtfs, "alpha:A1", 1, 30, 180), "beta:B2")).isEmpty();
    }

    @Test
    void transferLongerThanMaximumIsRejected() {
        assertThat(find(query(gtfs, "alpha:A1", 1, 0, 19), "beta:B2")).isEmpty();
        assertThat(find(query(gtfs, "alpha:A1", 1, 0, 20), "beta:B2")).isPresent();
    }

    @Test
    void transferAcrossMidnightWrapsToNextDay() {
        // NJ arrives 23:30, EN departs 00:10 -> 40 min wait, not -1400
        ReachableStation b2 = find(query(gtfs, "alpha:A4", 1, 0, 180), "beta:B2").orElseThrow();

        assertThat(b2.getTotalDurationMinutes()).isEqualTo(140); // 40 ride + 40 wait + 60 ride
        assertThat(b2.getLegs()).extracting(JourneyLeg::getTrainName)
                .containsExactly("NJ", null, "EN");
    }

    @Test
    void waitUpToTheCeilingIsAllowed() {
        int ceiling = SearchOptions.MAX_TRANSFER_WAIT_MINUTES;

        assertThat(find(query(gtfs, "alpha:A1", 1, ceiling, ceiling), "alpha:A2")).isPresent();
        assertThat(find(query(gtfs, "alpha:A1", 1, 0, ceiling), "beta:B2")).isPresent();
    }

    // B2: the faster T6 evening train must not hide the T1 -> U1 connection
    @Test
    void slowerEarlierArrivalIsKeptWhenItEnablesAFasterTransfer() throws Exception {
        TransitGraph withFastTrain = shared("alpha-fast-train", "beta");

        ReachableStation b2 = find(query(withFastTrain, "alpha:A1", 1, 0, 180), "beta:B2").orElseThrow();

        assertThat(b2.getTotalDurationMinutes()).isEqualTo(120); // not 250 via T6 -> U3
    }

    // B3: the faster Y2 arrival misses Y3 with a 5 min minimum, the slower Y1 arrival still catches it
    @Test
    void minimumTransferTimeKeepsTheSlowerArrivalThatCatchesTheTrain() throws Exception {
        TransitGraph epsilon = shared("epsilon");

        assertThat(find(query(epsilon, "epsilon:E1", 1, 0, 180), "epsilon:E4")).get()
                .extracting(ReachableStation::getTotalDurationMinutes).isEqualTo(40); // Y2, 2 min wait, Y3
        assertThat(find(query(epsilon, "epsilon:E1", 1, 5, 180), "epsilon:E4")).get()
                .extracting(ReachableStation::getTotalDurationMinutes).isEqualTo(90); // Y1, 20 min wait, Y3
    }

    // B4: with the longest allowed wait, E6 is reached with 1 transfer and a 4.5 h wait, which is over the time limit
    @Test
    void stationOverTheTimeLimitWithFewestTransfersShowsTheFasterPathWithMoreTransfers() throws Exception {
        ReachabilityService service = service(shared("epsilon"));
        int longestWait = SearchOptions.MAX_TRANSFER_WAIT_MINUTES;

        ReachableStation anyTime = service.journey(VISITOR, request("epsilon:E1", 2, 0, longestWait, null),
                "epsilon:E6").orElseThrow();
        ReachableStation withinTwoHours = service.journey(VISITOR, request("epsilon:E1", 2, 0, longestWait, 2.0),
                "epsilon:E6").orElseThrow();

        assertThat(anyTime.getTransfers()).isEqualTo(1);
        assertThat(anyTime.getTotalDurationMinutes()).isEqualTo(330); // X1, wait until 15:00, X4
        assertThat(withinTwoHours.getTransfers()).isEqualTo(2);
        assertThat(withinTwoHours.getTotalDurationMinutes()).isEqualTo(90); // X1, X2, X3
    }

    // B25: the faster weekend ZT7 is the best arrival at the hub, but the weekday ZT3 can only be reached from ZT1
    @Test
    void transferOnlyBoardsATrainThatRunsOnADayTheArrivingTrainRuns() throws Exception {
        Search search = query(shared("zeta"), "zeta:Z1", 1, 0, 180);

        ReachableStation weekday = find(search, "zeta:Z4").orElseThrow();
        assertThat(weekday.getTotalDurationMinutes()).isEqualTo(120); // ZT1 08:00, ZT3 09:30, not 90 via ZT7
        assertThat(weekday.getLegs().getFirst().getDepartureTime()).isEqualTo("08:00:00");
        assertThat(find(search, "zeta:Z3")).get()
                .extracting(ReachableStation::getTotalDurationMinutes).isEqualTo(90); // ZT7 08:30, ZT2 09:30
    }

    // B33, #274: ZT6 runs only on weekdays that calendar_dates.txt removes from ZT1's service, and nothing else leaves
    // Z1 on those days. The search compares exact dates, so it finds no journey whose trains share no day.
    @Test
    void trainsOnlyRunningOnDaysRemovedFromTheOtherDoNotConnect() throws Exception {
        Search search = query(shared("zeta"), "zeta:Z1", 2, 0, 180);

        assertThat(find(search, "zeta:Z6")).isEmpty();
        assertThat(find(search, "zeta:Z4")).isPresent();
    }

    // #274: ZT12 starts running on 2026-02-02, more than 4 weeks after the fixtures' today, 2026-01-01
    @Test
    void trainThatStartsRunningAfterTheFourWeeksAheadIsNotBoarded(@TempDir Path dir) throws Exception {
        Search fromNewYear = query(GtfsTestFixtures.load(dir.resolve("new-year"), "zeta"), "zeta:Z1", 0, 0, 180);
        Search twoWeeksLater = query(GtfsTestFixtures.load(dir.resolve("later"), LocalDate.of(2026, 1, 15), "zeta"),
                "zeta:Z1", 0, 0, 180);

        assertThat(find(fromNewYear, "zeta:Z10")).isEmpty();
        RunningDays late = find(twoWeeksLater, "zeta:Z10").orElseThrow().getRunningDays();
        // Only the days within the 4 weeks from 2026-01-15: 2026-02-02 to 2026-02-11
        assertThat(late.getDayCount()).isEqualTo(10);
        assertThat(late.getDates().getFirst()).isEqualTo("2026-02-02");
        assertThat(late.getLastDate()).isEqualTo("2026-02-11");
    }

    // #274: over the whole timetable ZT12 is boarded, and its days run to the end of its service
    @Test
    void wholeTimetableBoardsATrainThatStartsRunningAfterTheFourWeeks() throws Exception {
        ReachabilityService service = service(shared("zeta"));
        SearchRequest wholeTimetable = new SearchRequest("zeta:Z1", 0, 0, 180, null, null, "all");

        RunningDays late = service.journey(VISITOR, wholeTimetable, "zeta:Z10").orElseThrow().getRunningDays();

        assertThat(late.getDates().getFirst()).isEqualTo("2026-02-02");
        assertThat(late.getLastDate()).isEqualTo("2026-03-29");
    }

    // B25: Friday-only ZT4 arrives 23:30, Saturday-only ZT5 leaves 00:30, so they connect across midnight
    @Test
    void transferPastMidnightBoardsATrainRunningTheNextDay() throws Exception {
        ReachableStation night = find(query(shared("zeta"), "zeta:Z1", 1, 0, 180),
                "zeta:Z5").orElseThrow();

        assertThat(night.getTotalDurationMinutes()).isEqualTo(180); // 90 ride + 60 wait + 30 ride
    }

    @Test
    void journeyShowsTheDaysOnWhichAllItsTrainsRun(@TempDir Path dir) throws Exception {
        Search search = query(GtfsTestFixtures.load(dir, ZETA_FIRST_DAY, "zeta"), "zeta:Z1", 1, 0, 180);

        assertThat(find(search, "zeta:Z4")).get().extracting(ReachabilityServiceTest::weekdaysOf)
                .isEqualTo(MONDAY_TO_FRIDAY);
        // Counted from the Friday train; the Saturday one after midnight is a day later
        assertThat(find(search, "zeta:Z5")).get().extracting(ReachabilityServiceTest::weekdaysOf)
                .isEqualTo(List.of(FRIDAY));
    }

    // #186: each train runs on its own day, so the Saturday train after midnight says Saturday
    @Test
    void eachTrainOfAJourneyShowsTheDaysItRuns(@TempDir Path dir) throws Exception {
        ReachableStation night = find(query(GtfsTestFixtures.load(dir, ZETA_FIRST_DAY, "zeta"), "zeta:Z1", 1, 0, 180),
                "zeta:Z5").orElseThrow();

        assertThat(night.getLegs()).filteredOn(leg -> leg.getRunningDays() != null)
                .extracting(leg -> leg.getRunningDays().getWeekdays(), JourneyLeg::getBreaksCommonDay)
                .containsExactly(tuple(List.of(FRIDAY), false), tuple(List.of(6), false));
    }

    // The search keeps one of the twin trips ZT10/ZT11; the journey runs on the days of both
    @Test
    void rideRunsOnTheDaysOfEveryTripWithTheSameTimes() throws Exception {
        ReachableStation twin = find(query(shared("zeta"), "zeta:Z1", 0, 0, 180), "zeta:Z9")
                .orElseThrow();

        assertThat(weekdaysOf(twin)).isEqualTo(EVERY_WEEKDAY);
    }

    // B33: HT13 is loaded with the regular HT12, but leaves H7 at a time that runs on 2 days only
    @Test
    void rideEndsWhereItsTripLeavesAtATimeThatRunsOnFewDays() throws Exception {
        Search search = query(shared("eta"), "eta:H1", 0, 0, 180);

        assertThat(find(search, "eta:H7")).isPresent();
        assertThat(find(search, "eta:H8")).isEmpty();
    }

    // B31: on Sat 2026-03-28 only that weekend is left of zeta's services, which end on Sun 2026-03-29
    @Test
    void journeyCountsOnlyItsDaysFromToday(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, LocalDate.of(2026, 3, 28), "zeta");
        Search search = query(graph, "zeta:Z1", 1, 0, 180);

        assertThat(find(search, "zeta:Z9")).get().extracting(ReachableStation::getRunningDays)
                .isEqualTo(new RunningDays(List.of(), 2, List.of("2026-03-28", "2026-03-29"), "2026-03-29"));
        // ZT1 → ZT3 runs on weekdays only, and none is left
        assertThat(find(search, "zeta:Z4")).isEmpty();
    }

    // B31: zeta's last service day is 2026-03-29
    @Test
    void trainsWhoseDaysAreAllPastAreNotRidden(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, LocalDate.of(2026, 10, 6), "zeta");

        assertThat(find(query(graph, "zeta:Z1", 1, 0, 180), "zeta:Z2")).isEmpty();
    }

    // HT2 is 20 min faster than HT1 but runs on 8 days, HT1 on 27
    @Test
    void slightlyFasterTrainThatRunsOnFarFewerDaysLosesToTheRegularOne() throws Exception {
        ReachableStation end = find(query(shared("eta"), "eta:H1", 0, 0, 180), "eta:H2")
                .orElseThrow();

        assertThat(end.getLegs()).extracting(JourneyLeg::getTrainNumber).containsExactly("469");
        assertThat(end.getTotalDurationMinutes()).isEqualTo(120);
        assertThat(weekdaysOf(end)).isEqualTo(EVERY_WEEKDAY);
    }

    // HT4 runs on 8 days like HT2, but is 70 min faster than the regular HT3
    @Test
    void rareTrainMoreThanHalfAnHourFasterStillWins() throws Exception {
        ReachableStation far = find(query(shared("eta"), "eta:H1", 0, 0, 180), "eta:H3")
                .orElseThrow();

        assertThat(far.getLegs()).extracting(JourneyLeg::getTrainNumber).containsExactly("473");
        assertThat(far.getTotalDurationMinutes()).isEqualTo(110);
    }

    // Without its LONG service the feed covers 4 weeks, so 4 days are enough: HT14 with 7 days stays, and so does
    // HT13, here given the same 7 days, which may also be ridden on from H7
    @Test
    void aFeedOfFourWeeksKeepsTrainsOfFourDays(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.loadEdited(dir, "eta", file -> file
                .replaceAll("LONG,.*\n", "").replace("HR,RARE,HT13", "HR,SEVEN,HT13"));
        Search reached = query(graph, "eta:H1", 0, 0, 180);

        assertThat(find(reached, "eta:H4")).isPresent();
        assertThat(find(reached, "eta:H8")).isPresent();
        assertThat(find(reached, "eta:H6")).isEmpty(); // HT8 on 2 days
    }

    @Test
    void aLongFeedDropsTheSameTrains(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.loadEdited(dir, "eta", file -> file
                .replace("HR,RARE,HT13", "HR,SEVEN,HT13"));
        Search reached = query(graph, "eta:H1", 0, 0, 180);

        assertThat(find(reached, "eta:H4")).isEmpty();
        assertThat(find(reached, "eta:H8")).isEmpty();
    }

    // #400: HT5 as the train of HT2 (FEW) on 4 other days, on which it leaves 40 min later and ends elsewhere
    @Test
    void aRegularTrainIsKeptOnTheFewDaysItsTimesAreAltered(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.loadEdited(dir, "eta", file -> file
                .replace("HR,RARE,HT5,499", "HR,SPLITA,HT5,479"));

        assertThat(find(query(graph, "eta:H1", 0, 0, 180), "eta:H4")).isPresent();
    }

    // #400: the same without numbers of the trips, each on a route named after the train, as in Hungary's feed, which
    // on some days has a part of the train as a trip of its own, here HT8 from H2
    @Test
    void aRegularTrainNumberedByItsRouteIsKeptOnTheFewDaysItsTimesAreAltered(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.loadEdited(dir, "eta", file -> file
                .replace("HR,ER,NJ,Eta Night,2",
                        "HR,ER,NJ,Eta Night,2\nHR2,ER,IC 479 ETA,,2\nHR5,ER,IC 479 ETA,,2")
                .replace("HR,FEW,HT2,479", "HR2,FEW,HT2,").replace("HR,RARE,HT5,499", "HR5,SPLITA,HT5,")
                .replace("HR,RARE,HT8,", "HR2,FEW,HT8,").replace("HT8,14:00:00,14:00:00,H1", "HT8,14:00:00,14:00:00,H2"));

        assertThat(find(query(graph, "eta:H1", 0, 0, 180), "eta:H4")).isPresent();
    }

    // HT5 on 4 days on which the daily HT1 of its number runs too: no altered train, but one more
    @Test
    void aRareTrainBesideTheRegularOneOfItsNumberIsDropped(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.loadEdited(dir, "eta", file -> file
                .replace("HR,RARE,HT5,499", "HR,SPLITA,HT5,469"));

        assertThat(find(query(graph, "eta:H1", 0, 0, 180), "eta:H4")).isEmpty();
    }

    // HT6 and HT7 are one train of 8 days, here on two routes as Switzerland publishes it; without HT10, HT9 is rare
    @Test
    void theDaysOfATrainAreCountedOverItsRoutes(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.loadEdited(dir, "eta", file -> file
                .replace("HR,ER,NJ,Eta Night,2", "HR,ER,NJ,Eta Night,2\nHR2,ER,NJ,Eta Night,2")
                .replace("HR,SPLITB,HT7", "HR2,SPLITB,HT7").replace("HR,SPLITB,HT10,\n", ""));
        ReachableStation split = find(query(graph, "eta:H1", 0, 0, 180), "eta:H5").orElseThrow();

        assertThat(split.getLegs()).extracting(JourneyLeg::getTrainNumber).containsExactly("481");
        assertThat(split.getRunningDays().getDayCount()).isEqualTo(8);
    }

    // HT8 has no number; HT9 and HT10 of its line leave H1 at 15:00 on 8 days
    @ParameterizedTest
    @CsvSource({"15:10:00, true", "15:11:00, false"})
    void aRareTrainOfALineWithoutNumbersIsKeptWithinTenMinutesOfTheUsualOne(String departure, boolean kept,
                                                                            @TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.loadEdited(dir, "eta", file -> file
                .replace("HT8,14:00:00,14:00:00", "HT8," + departure + "," + departure)
                .replace("HT8,14:30:00,14:30:00", "HT8,15:40:00,15:40:00"));

        assertThat(find(query(graph, "eta:H1", 0, 0, 180), "eta:H6").isPresent()).isEqualTo(kept);
    }

    // ZT1 (weekdays, 52 days) is 20 min slower than ZT7 (weekends, 24 days)
    @Test
    void slowerTrainIsShownWhenItRunsOnTwiceAsManyDays() throws Exception {
        ReachableStation hub = find(query(shared("zeta"), "zeta:Z1", 0, 0, 180), "zeta:Z2")
                .orElseThrow();

        assertThat(hub.getTotalDurationMinutes()).isEqualTo(60);
        assertThat(weekdaysOf(hub)).isEqualTo(MONDAY_TO_FRIDAY);
    }

    // ZT8 leaves Z2 five minutes after ZT1 arrives, both trains of the line R9
    @Test
    void changingToAnotherTrainOfTheSameLineIsAChange(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.loadEdited(dir, "zeta", file -> file.replace("09:50:00", "09:05:00"));

        ReachableStation end = find(query(graph, "zeta:Z1", 1, 0, 180), "zeta:Z7").orElseThrow();

        assertThat(end.getLegs()).extracting(JourneyLeg::getType).containsExactly("TRAIN", "TRANSFER", "TRAIN");
    }

    // The same two trips, published under one train number, which the load joins only for the feeds it lists
    @Test
    void partsTheLoadDidNotJoinAreTheChangeTheSearchCounted(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.loadEdited(dir, "zeta", file -> file.replace("09:50:00", "09:05:00")
                .replace("trip_id\nZR", "trip_id,trip_short_name\nZR")
                .replace("WD,ZT1\n", "WD,ZT1,4711\n").replace("ALL,ZT8\n", "ALL,ZT8,4711\n"));

        ReachableStation end = find(query(graph, "zeta:Z1", 1, 0, 180), "zeta:Z7").orElseThrow();

        assertThat(end.getTransfers()).isOne();
        assertThat(end.getLegs()).extracting(JourneyLeg::getType).containsExactly("TRAIN", "TRANSFER", "TRAIN");
    }

    // B33: weekend ZT7 and daily ZT8 share a day, ZT8 and weekday ZT9 too, but all three share none. The faster
    // ZT7 ride on ZT8 must not cut off the slower weekday ZT1 ride that ZT9 needs.
    @Test
    void journeyWhoseTrainsShareNoDayGivesWayToOneThatRuns() throws Exception {
        ReachableStation end = find(query(shared("zeta"), "zeta:Z1", 2, 0, 180), "zeta:Z8")
                .orElseThrow();

        assertThat(end.getLegs().getFirst().getDepartureTime()).isEqualTo("08:00:00");
        assertThat(end.getTotalDurationMinutes()).isEqualTo(190); // ZT1 08:00, ZT8 09:50, ZT9 10:40 → 11:10
        assertThat(weekdaysOf(end)).isEqualTo(MONDAY_TO_FRIDAY);
    }

    @Test
    void journeyWithoutCalendarDataHasNoRunningDays() {
        ReachableStation b2 = borderJourney();

        assertThat(b2.getRunningDays()).isNull();
    }

    // F24: waiting 150 min at I2 exceeds the 60 min limit, so the search rides I2 → I3 → I2 instead
    @Test
    void journeyThatPassesAStationTwiceNamesIt() throws Exception {
        ReachableStation end = find(query(shared("iota"), "iota:I1", 3, 0, 60), "iota:I4")
                .orElseThrow();

        assertThat(end.getPathNames()).containsExactly("Iota Start", "Iota Hub", "Iota Loop", "Iota Hub", "Iota End");
        assertThat(end.getRoundTripStation()).isEqualTo("Iota Hub");
    }

    @Test
    void minutesAreThoseBetweenTheClockTimesShownHoweverManyStopsLieBetween() throws Exception {
        TransitGraph halves = shared("halfminute");

        ReachableStation hub = find(query(halves, "halfminute:U1", 0, 5, 180), "halfminute:U4").orElseThrow();
        assertThat(hub.getTotalDurationMinutes()).isEqualTo(44);
        ReachableStation end = find(query(halves, "halfminute:U1", 1, 5, 180), "halfminute:U5").orElseThrow();
        assertThat(end.getTotalDurationMinutes()).isEqualTo(80);
        assertThat(end.getLegs()).extracting(JourneyLeg::getDurationMinutes).containsExactly(44, 6, 30);
    }

    @Test
    void waitHalfAMinuteShortOfTheMinimumIsNotCaught() throws Exception {
        TransitGraph halves = shared("halfminute");

        assertThat(find(query(halves, "halfminute:U1", 1, 5, 180), "halfminute:U6")).isEmpty();
        assertThat(find(query(halves, "halfminute:U1", 1, 4, 180), "halfminute:U6")).isPresent();
    }

    // YT2 leaves on Friday evenings and calls at the hub at 25:10, which YT1 reaches at 01:00 of the next day
    @Test
    void aTrainThatLeftTheEveningBeforeIsCaughtAfterMidnight() throws Exception {
        TransitGraph nights = shared("latetrains");

        ReachableStation end = find(query(nights, "latetrains:Y1", 1, 5, 180), "latetrains:Y4").orElseThrow();

        assertThat(end.getTotalDurationMinutes()).isEqualTo(150);
        assertThat(end.getLegs()).extracting(JourneyLeg::getDurationMinutes).containsExactly(30, 10, 110);
        // It departs on Saturdays, and so does the night train from the hub
        assertThat(end.getRunningDays().getWeekdays()).containsExactly(6);
        assertThat(end.getRunningDays().getDates()).startsWith("2026-01-03", "2026-01-10");
        assertThat(end.getLegs().getLast().getRunningDays().getDates()).startsWith("2026-01-03", "2026-01-10");
    }

    // YT3 reaches the hub at 48:40, two days after its service day: at 00:40 of the day YT2 calls there
    @Test
    void anArrivalPastFortyEightHoursCatchesTheTrainOfTheDayBefore() throws Exception {
        TransitGraph nights = shared("latetrains");

        ReachableStation end = find(query(nights, "latetrains:Y5", 1, 5, 180), "latetrains:Y4").orElseThrow();

        assertThat(end.getLegs()).extracting(JourneyLeg::getDurationMinutes).containsExactly(2440, 30, 110);
        // On Thursdays: YT2 leaves on the Friday
        assertThat(end.getRunningDays().getDates()).startsWith("2026-01-01", "2026-01-08");
    }

    // YT5 ends where it started, at 23:00, and leaves again at 01:00: its next run is another train to change to
    @Test
    void aChangeToTheSameTrainsNextRunIsAChange() throws Exception {
        TransitGraph nights = shared("latetrains");

        ReachableStation halt = find(query(nights, "latetrains:Y1", 1, 5, 120), "latetrains:Y7").orElseThrow();

        assertThat(halt.getTotalDurationMinutes()).isEqualTo(360);
        assertThat(halt.getLegs()).extracting(JourneyLeg::getType).containsExactly("TRAIN", "TRANSFER", "TRAIN");
        assertThat(halt.getLegs()).extracting(JourneyLeg::getDurationMinutes).containsExactly(120, 120, 120);
    }

    @Test
    void journeyThatPassesEveryStationOnceHasNoRoundTrip() throws Exception {
        ReachableStation end = find(query(shared("iota"), "iota:I1", 3, 0, 180), "iota:I4")
                .orElseThrow();

        assertThat(end.getTransfers()).isEqualTo(1);
        assertThat(end.getRoundTripStation()).isNull();
    }

    @Test
    void journeyToAStationOutOfReachOrToTheStartIsEmpty() {
        ReachabilityService service = service(gtfs);
        SearchRequest request = request("alpha:A1", 0, 0, 180, null);

        assertThat(service.journey(VISITOR, request, "beta:B2")).isEmpty();
        assertThat(service.journey(VISITOR, request, "alpha:A1")).isEmpty();
    }

    /** A1 → B2 over the border: T1, then U1. */
    private ReachableStation borderJourney() {
        return find(query(gtfs, "alpha:A1", 1, 0, 180), "beta:B2").orElseThrow();
    }

    private static List<Integer> weekdaysOf(ReachableStation station) {
        return station.getRunningDays().getWeekdays();
    }


    private static ReachabilityService service(TransitGraph graph) {
        return GtfsTestFixtures.reachabilityService(graph);
    }

    private record Search(ReachabilityService service, SearchRequest request) {}

    private Search query(TransitGraph data, String start, int maxTransfers, int minTransferMins, int maxTransferMins) {
        return new Search(service(data), request(start, maxTransfers, minTransferMins, maxTransferMins, null));
    }

    private static Optional<ReachableStation> find(Search search, String stopId) {
        return search.service().journey(VISITOR, search.request(), stopId);
    }

    // #19: a result's stations come from the graph it was searched on, even after a reload replaced that graph
    @Test
    void aResultIsDescribedByTheGraphItWasSearchedOn(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir.resolve("before"), "alpha", "beta");
        CompactResult result = GtfsTestFixtures.liveResult(graph, "alpha:A1", 1);

        graph.serve(GtfsTestFixtures.network(dir.resolve("after"), "omega").servedData(graph.todayEpochDay()));

        CompactResult.PathSummary path = result.path("alpha:A2").orElseThrow();
        ReachableStationSummary summary = new JourneyLegBuilder()
                .toSummary(result.served().station("alpha:A2"), path, NetworkMode.LIVE);
        assertThat(summary.getStopName()).isEqualTo("Alpha North");
    }
}

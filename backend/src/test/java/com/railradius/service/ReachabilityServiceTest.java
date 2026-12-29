package com.railradius.service;

import com.railradius.dto.FoundStations;
import com.railradius.dto.JourneyLeg;
import com.railradius.dto.ReachableStation;
import com.railradius.dto.ReachableStationSummary;
import com.railradius.dto.RunningDays;
import com.railradius.dto.SearchError;
import com.railradius.service.SearchRequestValidator.SearchRequest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static com.railradius.service.Eventually.eventually;
import static com.railradius.service.GtfsTestFixtures.VISITOR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

class ReachabilityServiceTest {

    // What SearchRateLimiter charges over the 4 weeks for 10 transfers at the 360-min max wait
    private static final int BIG_SEARCH_COST = 36;
    private static final int SERVICE_UNAVAILABLE = 503;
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

    @BeforeAll
    static void loadFixture() throws Exception {
        gtfs = GtfsTestFixtures.load(tempDir, "alpha", "beta");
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
    void oneTransferReachesStationBehindTheBorder() {
        ReachableStation b2 = find(query(gtfs, "alpha:A1", 1, 0, 180), "beta:B2").orElseThrow();

        assertThat(b2.getTransfers()).isEqualTo(1);
        assertThat(b2.getTotalDurationMinutes()).isEqualTo(120); // 60 ride + 20 wait + 40 ride
        assertThat(b2.getPathNames())
                .containsExactly("Alpha Central", "Alpha North", "Border Town Station", "Beta City");
    }

    @Test
    void legsMergeSegmentsOfTheSameTripAndInsertTransfers() {
        ReachableStation b2 = find(query(gtfs, "alpha:A1", 1, 0, 180), "beta:B2").orElseThrow();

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
        ReachableStation b2 = find(query(gtfs, "alpha:A1", 1, 0, 180), "beta:B2").orElseThrow();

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
        ReachableStation b2 = find(query(gtfs, "alpha:A1", 1, 0, 180), "beta:B2").orElseThrow();

        assertThat(b2.getLegs().get(0).getToStation()).isEqualTo("Border Town Station");
        assertThat(b2.getLegs().get(1).getFromStation()).isEqualTo("Border Town Station");
    }

    @Test
    void legsCarryTheStopIdsOfTheirPathStations() {
        // T1 runs A1 → A2 → A3 (merged into beta:B1), U1 continues to B2
        ReachableStation b2 = find(query(gtfs, "alpha:A1", 1, 0, 180), "beta:B2").orElseThrow();

        assertThat(b2.getPath()).containsExactly("alpha:A1", "alpha:A2", "beta:B1", "beta:B2");
        assertThat(b2.getLegs()).extracting(JourneyLeg::getFromStopId)
                .containsExactly("alpha:A1", "beta:B1", "beta:B1");
        assertThat(b2.getLegs()).extracting(JourneyLeg::getToStopId)
                .containsExactly("beta:B1", "beta:B1", "beta:B2");
    }

    // #242: pi's times are on Brussels time, rho's on London time, an hour behind
    @Test
    void transferBetweenFeedsInDifferentTimeZonesWaitsByOneClock(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "pi", "rho");
        ReachableStation cambridge = find(query(graph, "pi:PB", 1, 0, 180), "rho:RC").orElseThrow();

        // PT1 arrives 08:00 Brussels time, 07:00 in London: RT1 (06:50) has left, RT2 (07:20) leaves 20 min later
        assertThat(cambridge.getLegs())
                .extracting(JourneyLeg::getDepartureTime, JourneyLeg::getArrivalTime, JourneyLeg::getDurationMinutes)
                .containsExactly(tuple("06:00:00", "07:00:00", 120), tuple(null, null, 20),
                        tuple("07:20:00", "08:00:00", 40));
        assertThat(cambridge.getTotalDurationMinutes()).isEqualTo(180);
    }

    @Test
    void stationsOfAFeedInUtcShowTheTimeOfTheirNeighbours(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "pi", "utcstops");
        ReachableStation namur = find(query(graph, "utcstops:YG", 0, 0, 180), "utcstops:YN").orElseThrow();

        // YT1 runs from 05:00 to 06:10 UTC, an hour behind Brussels in winter
        assertThat(namur.getLegs())
                .extracting(JourneyLeg::getDepartureTime, JourneyLeg::getArrivalTime, JourneyLeg::getDurationMinutes)
                .containsExactly(tuple("06:00:00", "07:10:00", 70));
    }

    // #257: the test feed in America is a network of its own, far from Europe's
    @Test
    void searchesNeverCrossBetweenEuropeAndAmerica(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "alpha", "beta", "testamerica");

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
    void stationAndLegsCarryTheCountries(@TempDir Path dir) throws Exception {
        // KT1 runs from K1 in KA to L1 in LA (K3 was snapped into it), then LT1 continues to L2
        TransitGraph graph = GtfsTestFixtures.load(dir, "kappa", "lambda");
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

    // B41, B42: a request outside the API's bounds costs no budget, searches nothing and stores nothing
    @Test
    void invalidRequestsAreRejectedBeforeTheyAreChargedOrStored() {
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(gtfs);
        ReachabilityService service = serviceWithBudgetForOneBigSearch(cache);
        List<SearchRequest> invalid = List.of(
                request("alpha:A1", -1, 0, 180, null),
                request("alpha:A1", 11, 0, 180, null),
                request("alpha:A1", 1, -1, 180, null),
                request("alpha:A1", 1, 0, 361, null),
                request("alpha:A1", 1, 30, 20, null),
                request("alpha:A1", 1, 0, 180, Double.NaN),
                request("alpha:A1", 1, 0, 180, 0.0),
                request("alpha:A1", 1, 0, 180, 25.0),
                request("alpha:NOPE", 1, 0, 180, null),
                request(null, 1, 0, 180, null));

        for (SearchRequest request : invalid) {
            RecordingEmitter emitter = new RecordingEmitter();
            service.calculateReachabilityStreaming(VISITOR, request, null, emitter);

            assertThat(emitter.texts).as("%s", request).anyMatch(text -> text.contains("event:error"));
            assertThat(emitter.completed).isTrue();
            assertThatThrownBy(() -> service.journey(VISITOR, request, "alpha:A2"))
                    .isInstanceOf(SearchRefusal.class);
        }
        assertThat(cache.contains(new SearchOptions("alpha:NOPE", 1, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS))).isFalse();
        RecordingEmitter fullBudget = new RecordingEmitter();
        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 5), null, fullBudget);
        assertThat(fullBudget.done().get("total")).isEqualTo(fullBudget.streamedStopIds().size());
    }

    // B2: the faster T6 evening train must not hide the T1 -> U1 connection
    @Test
    void slowerEarlierArrivalIsKeptWhenItEnablesAFasterTransfer(@TempDir Path dir) throws Exception {
        TransitGraph withFastTrain = GtfsTestFixtures.load(dir, "alpha-fast-train", "beta");

        ReachableStation b2 = find(query(withFastTrain, "alpha:A1", 1, 0, 180), "beta:B2").orElseThrow();

        assertThat(b2.getTotalDurationMinutes()).isEqualTo(120); // not 250 via T6 -> U3
    }

    // B3: the faster Y2 arrival misses Y3 with a 5 min minimum, the slower Y1 arrival still catches it
    @Test
    void minimumTransferTimeKeepsTheSlowerArrivalThatCatchesTheTrain(@TempDir Path dir) throws Exception {
        TransitGraph epsilon = GtfsTestFixtures.load(dir, "epsilon");

        assertThat(find(query(epsilon, "epsilon:E1", 1, 0, 180), "epsilon:E4")).get()
                .extracting(ReachableStation::getTotalDurationMinutes).isEqualTo(40); // Y2, 2 min wait, Y3
        assertThat(find(query(epsilon, "epsilon:E1", 1, 5, 180), "epsilon:E4")).get()
                .extracting(ReachableStation::getTotalDurationMinutes).isEqualTo(90); // Y1, 20 min wait, Y3
    }

    // B4: with the longest allowed wait, E6 is reached with 1 transfer and a 4.5 h wait, which is over the time limit
    @Test
    void stationOverTheTimeLimitWithFewestTransfersShowsTheFasterPathWithMoreTransfers(@TempDir Path dir)
            throws Exception {
        ReachabilityService service = service(GtfsTestFixtures.load(dir, "epsilon"));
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
    void transferOnlyBoardsATrainThatRunsOnADayTheArrivingTrainRuns(@TempDir Path dir) throws Exception {
        Search search = query(GtfsTestFixtures.load(dir, "zeta"), "zeta:Z1", 1, 0, 180);

        ReachableStation weekday = find(search, "zeta:Z4").orElseThrow();
        assertThat(weekday.getTotalDurationMinutes()).isEqualTo(120); // ZT1 08:00, ZT3 09:30, not 90 via ZT7
        assertThat(weekday.getLegs().getFirst().getDepartureTime()).isEqualTo("08:00:00");
        assertThat(find(search, "zeta:Z3")).get()
                .extracting(ReachableStation::getTotalDurationMinutes).isEqualTo(90); // ZT7 08:30, ZT2 09:30
    }

    // B33, #274: ZT6 runs only on weekdays that calendar_dates.txt removes from ZT1's service, and nothing else leaves
    // Z1 on those days. The search compares exact dates, so it finds no journey whose trains share no day.
    @Test
    void trainsOnlyRunningOnDaysRemovedFromTheOtherDoNotConnect(@TempDir Path dir) throws Exception {
        Search search = query(GtfsTestFixtures.load(dir, "zeta"), "zeta:Z1", 2, 0, 180);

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
    void wholeTimetableBoardsATrainThatStartsRunningAfterTheFourWeeks(@TempDir Path dir) throws Exception {
        ReachabilityService service = service(GtfsTestFixtures.load(dir, "zeta"));
        SearchRequest wholeTimetable = new SearchRequest("zeta:Z1", 0, 0, 180, null, null, "all");

        RunningDays late = service.journey(VISITOR, wholeTimetable, "zeta:Z10").orElseThrow().getRunningDays();

        assertThat(late.getDates().getFirst()).isEqualTo("2026-02-02");
        assertThat(late.getLastDate()).isEqualTo("2026-03-29");
    }

    // B25: Friday-only ZT4 arrives 23:30, Saturday-only ZT5 leaves 00:30, so they connect across midnight
    @Test
    void transferPastMidnightBoardsATrainRunningTheNextDay(@TempDir Path dir) throws Exception {
        ReachableStation night = find(query(GtfsTestFixtures.load(dir, "zeta"), "zeta:Z1", 1, 0, 180),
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
    void rideRunsOnTheDaysOfEveryTripWithTheSameTimes(@TempDir Path dir) throws Exception {
        ReachableStation twin = find(query(GtfsTestFixtures.load(dir, "zeta"), "zeta:Z1", 0, 0, 180), "zeta:Z9")
                .orElseThrow();

        assertThat(weekdaysOf(twin)).isEqualTo(EVERY_WEEKDAY);
    }

    // B33: HT13 is loaded with the regular HT12, but leaves H7 at a time that runs on 2 days only
    @Test
    void rideEndsWhereItsTripLeavesAtATimeThatRunsOnFewDays(@TempDir Path dir) throws Exception {
        Search search = query(GtfsTestFixtures.load(dir, "eta"), "eta:H1", 0, 0, 180);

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
    void slightlyFasterTrainThatRunsOnFarFewerDaysLosesToTheRegularOne(@TempDir Path dir) throws Exception {
        ReachableStation end = find(query(GtfsTestFixtures.load(dir, "eta"), "eta:H1", 0, 0, 180), "eta:H2")
                .orElseThrow();

        assertThat(end.getLegs()).extracting(JourneyLeg::getTrainNumber).containsExactly("469");
        assertThat(end.getTotalDurationMinutes()).isEqualTo(120);
        assertThat(weekdaysOf(end)).isEqualTo(EVERY_WEEKDAY);
    }

    // HT4 runs on 8 days like HT2, but is 70 min faster than the regular HT3
    @Test
    void rareTrainMoreThanHalfAnHourFasterStillWins(@TempDir Path dir) throws Exception {
        ReachableStation far = find(query(GtfsTestFixtures.load(dir, "eta"), "eta:H1", 0, 0, 180), "eta:H3")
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

    // ZT1 (weekdays, 52 days) is 20 min slower than ZT7 (weekends, 24 days)
    @Test
    void slowerTrainIsShownWhenItRunsOnTwiceAsManyDays(@TempDir Path dir) throws Exception {
        ReachableStation hub = find(query(GtfsTestFixtures.load(dir, "zeta"), "zeta:Z1", 0, 0, 180), "zeta:Z2")
                .orElseThrow();

        assertThat(hub.getTotalDurationMinutes()).isEqualTo(60);
        assertThat(weekdaysOf(hub)).isEqualTo(MONDAY_TO_FRIDAY);
    }

    // ZT8 leaves Z2 in the minute ZT1 arrives, both trains of the line R9
    @Test
    void changingToAnotherTrainOfTheSameLineIsAChange(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.loadEdited(dir, "zeta", file -> file.replace("09:50:00", "09:00:00"));

        ReachableStation end = find(query(graph, "zeta:Z1", 1, 0, 180), "zeta:Z7").orElseThrow();

        assertThat(end.getLegs()).extracting(JourneyLeg::getType).containsExactly("TRAIN", "TRANSFER", "TRAIN");
    }

    // The same two trips, published under one train number
    @Test
    void partsOfATrainWithOneNumberAreOneRide(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.loadEdited(dir, "zeta", file -> file.replace("09:50:00", "09:00:00")
                .replace("trip_id\nZR", "trip_id,trip_short_name\nZR")
                .replace("WD,ZT1\n", "WD,ZT1,4711\n").replace("ALL,ZT8\n", "ALL,ZT8,4711\n"));

        ReachableStation end = find(query(graph, "zeta:Z1", 1, 0, 180), "zeta:Z7").orElseThrow();

        assertThat(end.getLegs()).singleElement().extracting(JourneyLeg::getToStopId).isEqualTo("zeta:Z7");
    }

    // A train a feed cuts goes on within a minute; 2 min later, it is the next one of that number
    @ParameterizedTest
    @CsvSource({"09:01:00, TRAIN", "09:02:00, TRAIN TRANSFER TRAIN"})
    void partsOfOneNumberAreOneRideOnlyWhereTheTrainGoesOnAtOnce(String departure, String legs, @TempDir Path dir)
            throws Exception {
        TransitGraph graph = GtfsTestFixtures.loadEdited(dir, "zeta", file -> file.replace("09:50:00", departure)
                .replace("trip_id\nZR", "trip_id,trip_short_name\nZR")
                .replace("WD,ZT1\n", "WD,ZT1,4711\n").replace("ALL,ZT8\n", "ALL,ZT8,4711\n"));

        ReachableStation end = find(query(graph, "zeta:Z1", 1, 0, 180), "zeta:Z7").orElseThrow();

        assertThat(end.getLegs()).extracting(JourneyLeg::getType).containsExactly(legs.split(" "));
    }

    @Test
    void twoLinesTrainsOfOneNumberAreTwoRides(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.loadEdited(dir, "zeta", file -> file.replace("09:50:00", "09:00:00")
                .replace("ZR,R9,Zeta Regional,2", "ZR,R9,Zeta Regional,2\nZS,R7,Zeta Other,2")
                .replace("trip_id\nZR", "trip_id,trip_short_name\nZR")
                .replace("WD,ZT1\n", "WD,ZT1,4711\n").replace("ZR,ALL,ZT8\n", "ZS,ALL,ZT8,4711\n"));

        ReachableStation end = find(query(graph, "zeta:Z1", 1, 0, 180), "zeta:Z7").orElseThrow();

        assertThat(end.getLegs()).extracting(JourneyLeg::getType).containsExactly("TRAIN", "TRANSFER", "TRAIN");
    }

    // B33: weekend ZT7 and daily ZT8 share a day, ZT8 and weekday ZT9 too, but all three share none. The faster
    // ZT7 ride on ZT8 must not cut off the slower weekday ZT1 ride that ZT9 needs.
    @Test
    void journeyWhoseTrainsShareNoDayGivesWayToOneThatRuns(@TempDir Path dir) throws Exception {
        ReachableStation end = find(query(GtfsTestFixtures.load(dir, "zeta"), "zeta:Z1", 2, 0, 180), "zeta:Z8")
                .orElseThrow();

        assertThat(end.getLegs().getFirst().getDepartureTime()).isEqualTo("08:00:00");
        assertThat(end.getTotalDurationMinutes()).isEqualTo(190); // ZT1 08:00, ZT8 09:50, ZT9 10:40 → 11:10
        assertThat(weekdaysOf(end)).isEqualTo(MONDAY_TO_FRIDAY);
    }

    @Test
    void journeyWithoutCalendarDataHasNoRunningDays() {
        ReachableStation b2 = find(query(gtfs, "alpha:A1", 1, 0, 180), "beta:B2").orElseThrow();

        assertThat(b2.getRunningDays()).isNull();
    }

    // F24: waiting 150 min at I2 exceeds the 60 min limit, so the search rides I2 → I3 → I2 instead
    @Test
    void journeyThatPassesAStationTwiceNamesIt(@TempDir Path dir) throws Exception {
        ReachableStation end = find(query(GtfsTestFixtures.load(dir, "iota"), "iota:I1", 3, 0, 60), "iota:I4")
                .orElseThrow();

        assertThat(end.getPathNames()).containsExactly("Iota Start", "Iota Hub", "Iota Loop", "Iota Hub", "Iota End");
        assertThat(end.getRoundTripStation()).isEqualTo("Iota Hub");
    }

    @Test
    void minutesAreThoseBetweenTheClockTimesShownHoweverManyStopsLieBetween(@TempDir Path dir) throws Exception {
        TransitGraph halves = GtfsTestFixtures.load(dir, "halfminute");

        ReachableStation hub = find(query(halves, "halfminute:U1", 0, 5, 180), "halfminute:U4").orElseThrow();
        assertThat(hub.getTotalDurationMinutes()).isEqualTo(44);
        ReachableStation end = find(query(halves, "halfminute:U1", 1, 5, 180), "halfminute:U5").orElseThrow();
        assertThat(end.getTotalDurationMinutes()).isEqualTo(80);
        assertThat(end.getLegs()).extracting(JourneyLeg::getDurationMinutes).containsExactly(44, 6, 30);
    }

    @Test
    void waitHalfAMinuteShortOfTheMinimumIsNotCaught(@TempDir Path dir) throws Exception {
        TransitGraph halves = GtfsTestFixtures.load(dir, "halfminute");

        assertThat(find(query(halves, "halfminute:U1", 1, 5, 180), "halfminute:U6")).isEmpty();
        assertThat(find(query(halves, "halfminute:U1", 1, 4, 180), "halfminute:U6")).isPresent();
    }

    // YT2 leaves on Friday evenings and calls at the hub at 25:10, which YT1 reaches at 01:00 of the next day
    @Test
    void aTrainThatLeftTheEveningBeforeIsCaughtAfterMidnight(@TempDir Path dir) throws Exception {
        TransitGraph nights = GtfsTestFixtures.load(dir, "latetrains");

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
    void anArrivalPastFortyEightHoursCatchesTheTrainOfTheDayBefore(@TempDir Path dir) throws Exception {
        TransitGraph nights = GtfsTestFixtures.load(dir, "latetrains");

        ReachableStation end = find(query(nights, "latetrains:Y5", 1, 5, 180), "latetrains:Y4").orElseThrow();

        assertThat(end.getLegs()).extracting(JourneyLeg::getDurationMinutes).containsExactly(2440, 30, 110);
        // On Thursdays: YT2 leaves on the Friday
        assertThat(end.getRunningDays().getDates()).startsWith("2026-01-01", "2026-01-08");
    }

    // YT5 ends where it started, at 23:00, and leaves again at 01:00: its next run is another train to change to
    @Test
    void aChangeToTheSameTrainsNextRunIsAChange(@TempDir Path dir) throws Exception {
        TransitGraph nights = GtfsTestFixtures.load(dir, "latetrains");

        ReachableStation halt = find(query(nights, "latetrains:Y1", 1, 5, 120), "latetrains:Y7").orElseThrow();

        assertThat(halt.getTotalDurationMinutes()).isEqualTo(360);
        assertThat(halt.getLegs()).extracting(JourneyLeg::getType).containsExactly("TRAIN", "TRANSFER", "TRAIN");
        assertThat(halt.getLegs()).extracting(JourneyLeg::getDurationMinutes).containsExactly(120, 120, 120);
    }

    @Test
    void journeyThatPassesEveryStationOnceHasNoRoundTrip(@TempDir Path dir) throws Exception {
        ReachableStation end = find(query(GtfsTestFixtures.load(dir, "iota"), "iota:I1", 3, 0, 180), "iota:I4")
                .orElseThrow();

        assertThat(end.getTransfers()).isEqualTo(1);
        assertThat(end.getRoundTripStation()).isNull();
    }

    @Test
    void doneEventCountsOnlyStationsWithinMaxJourneyTime() {
        // A2 (30 min) and A3/B1 (60 min) fit into 1 h, B2 (120 min) does not
        RecordingEmitter emitter = new RecordingEmitter();
        ReachabilityService service = service(gtfs);
        service.calculateReachabilityStreaming(VISITOR, request("alpha:A1", 1, 0, 180, 1.0), null, emitter);

        assertThat(emitter.streamedStations()).hasSize(2);
        assertThat(emitter.done().get("total")).isEqualTo(2);
    }

    @Test
    void uncachedStreamSendsEachStationOnceAndMatchesTheCachedRepeat() {
        ReachabilityService service = service(gtfs);
        SearchRequest request = request("alpha:A1", 1, 0, 180, null);

        RecordingEmitter first = new RecordingEmitter();
        service.calculateReachabilityStreaming(VISITOR, request, null, first);
        RecordingEmitter repeat = new RecordingEmitter();
        service.calculateReachabilityStreaming(VISITOR, request, null, repeat);

        assertThat(first.streamedStopIds()).doesNotHaveDuplicates().doesNotContain("alpha:A1");
        assertThat(first.streamedStopIds()).containsExactlyInAnyOrderElementsOf(repeat.streamedStopIds());
        assertThat(first.done().get("total")).isEqualTo(first.streamedStopIds().size());
        assertThat(repeat.done().get("total")).isEqualTo(repeat.streamedStopIds().size());
    }

    // B4 while streaming by round: E6 is first reached in round 1, but only round 2 brings it within the time limit
    @Test
    void streamWithATimeLimitSendsTheStationsThatHaveAJourney(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "epsilon");
        ReachabilityService service = service(graph);
        SearchRequest request = request("epsilon:E1", 2, 0, SearchOptions.MAX_TRANSFER_WAIT_MINUTES, 2.0);

        RecordingEmitter emitter = new RecordingEmitter();
        service.calculateReachabilityStreaming(VISITOR, request, null, emitter);
        List<ReachableStation> expected = graph.getAllStations().keySet().stream()
                .flatMap(stopId -> service.journey(VISITOR, request, stopId).stream())
                .toList();

        assertThat(emitter.streamedStations())
                .extracting(ReachableStationSummary::getStopId, ReachableStationSummary::getTransfers,
                        ReachableStationSummary::getTotalDurationMinutes)
                .containsExactlyInAnyOrderElementsOf(expected.stream()
                        .map(station -> tuple(station.getStopId(), station.getTransfers(),
                                station.getTotalDurationMinutes()))
                        .toList());
        assertThat(emitter.streamedStopIds()).contains("epsilon:E6");
    }

    // Rounds are sent off the search thread (#84), still one after the other, and the done event after all of them
    @Test
    void streamSendsTheRoundsInOrderAndTheDoneEventLast(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "epsilon");
        RecordingEmitter emitter = new RecordingEmitter();

        service(graph).calculateReachabilityStreaming(VISITOR,
                request("epsilon:E1", 2, 0, SearchOptions.MAX_TRANSFER_WAIT_MINUTES, null), null, emitter);

        assertThat(emitter.streamedStations()).extracting(ReachableStationSummary::getTransfers)
                .isSorted().contains(0, 1, 2);
        assertThat(emitter.texts.getLast()).contains("event:done");
    }

    @Test
    void aPageFromBeforeTheShortFormatIsAskedToReload() {
        RecordingEmitter emitter = new RecordingEmitter();

        service(gtfs).refuseOutdatedPage(emitter);

        assertThat(emitter.searchError().getReason()).isEqualTo("PAGE_OUTDATED");
        assertThat(emitter.searchError().getMessage()).contains("reload the page", "lade die Seite neu");
        assertThat(emitter.completed).isTrue();
    }

    @Test
    void streamStopsSearchingWhenTheClientIsGone() {
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(gtfs);
        ReachabilityService service = serviceSendingOnTheSearchThread(cache, GtfsTestFixtures.gate(1, 0));
        GoneClientEmitter emitter = new GoneClientEmitter();

        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 3), null, emitter);

        assertThat(emitter.sendAttempts).isEqualTo(1);
        assertThat(cache.contains(new SearchOptions("alpha:A1", 3, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS))).isFalse();
    }

    @Test
    void clientGoneBeforeTheDoneEventEndsTheStreamWithoutAnErrorEvent() {
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(gtfs);
        ReachabilityService service = GtfsTestFixtures.reachabilityService(gtfs, cache);
        // Spring's send after a timeout or a gone client fails like this
        RecordingEmitter emitter = new RecordingEmitter() {
            @Override
            public void send(SseEventBuilder event) {
                if (text(event.build().stream().map(DataWithMediaType::getData).toList()).contains("event:done")) {
                    throw new IllegalStateException("ResponseBodyEmitter has already completed");
                }
                super.send(event);
            }
        };

        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 3), null, emitter);

        assertThat(emitter.texts).noneMatch(text -> text.contains("event:error"));
        assertThat(emitter.completed).isTrue();
        assertThat(cache.contains(new SearchOptions("alpha:A1", 3, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS))).isTrue();
    }

    @Test
    void streamThatTimedOutStopsSearchingAndFreesItsPermit() {
        SearchGate gate = GtfsTestFixtures.gate(1, 0);
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(gtfs);
        ReachabilityService service = serviceSendingOnTheSearchThread(cache, gate);
        // Spring's timeout marks the emitter complete just like this, so every later send fails
        SseEmitter emitter = new SseEmitter();
        emitter.complete();

        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 3), null, emitter);

        assertThat(cache.contains(new SearchOptions("alpha:A1", 3, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS))).isFalse();
        assertThat(gate.runIfFree(() -> true)).isPresent();
    }

    @Test
    void clientThatStopsReadingDoesNotKeepTheSearchFromFinishingAndFreeingItsPermit() throws Exception {
        SearchGate gate = GtfsTestFixtures.gate(1, 0);
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(gtfs);
        ReachabilityService service = serviceWithGate(cache, gate, NativeReachabilitySearch.NO_DEADLINE);
        StalledClientEmitter emitter = new StalledClientEmitter();

        Thread stream = Thread.ofVirtual().start(
                () -> service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 3), null, emitter));
        try {
            assertThat(emitter.firstSendWaits.await(HeldPermit.TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            // While the first round's send still waits (GHSA-9rg5-w5wc-3q94)
            assertThat(eventually(() -> cache.contains(new SearchOptions("alpha:A1", 3, 0, 180, NetworkMode.LIVE,
                    SearchHorizon.FOUR_WEEKS))))
                    .isTrue();
            assertThat(eventually(() -> gate.runIfFree(() -> true).isPresent())).isTrue();
        } finally {
            emitter.reading.countDown();
        }
        assertThat(stream.join(HeldPermit.TIMEOUT)).isTrue();
        RecordingEmitter repeat = new RecordingEmitter();
        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 3), null, repeat);
        assertThat(emitter.streamedStations()).extracting(ReachableStationSummary::getTransfers).isSorted();
        assertThat(emitter.streamedStopIds()).containsExactlyInAnyOrderElementsOf(repeat.streamedStopIds());
        assertThat(emitter.done().get("total")).isEqualTo(emitter.streamedStopIds().size());
    }

    @Test
    void streamTurnedAwayWhenTheSearchQueueIsFullEndsWithAnErrorEvent() throws Exception {
        SearchGate gate = GtfsTestFixtures.gate(1, 0);
        ReachabilityService service = serviceWithGate(GtfsTestFixtures.reachabilityCache(gtfs), gate,
                NativeReachabilitySearch.NO_DEADLINE);
        RecordingEmitter emitter = new RecordingEmitter();

        try (HeldPermit ignored = new HeldPermit(gate)) {
            service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 1), null, emitter);
        }

        // completeWithError would hand the exception to Spring after the response is committed and log it (B39)
        assertThat(emitter.texts).anyMatch(text -> text.contains("event:error"));
        assertThat(emitter.completed).isTrue();
        assertThat(emitter.error).isNull();
        assertThat(emitter.streamedStations()).isEmpty();
    }

    @Test
    void streamOverTheSearchBudgetEndsWithAnErrorEventAndSearchesNothing() {
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(gtfs);
        ReachabilityService service = serviceWithBudgetForOneBigSearch(cache);
        service.calculateReachabilityStreaming(VISITOR, request("alpha:A1", 10, 0, 360, null), null,
                new RecordingEmitter());

        RecordingEmitter emitter = new RecordingEmitter();
        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A2", 0), null, emitter);

        assertThat(emitter.searchError()).extracting(SearchError::getReason).isEqualTo("TOO_MANY_SEARCHES");
        assertThat(emitter.searchError().getWaitSeconds()).isPositive();
        assertThat(emitter.completed).isTrue();
        assertThat(emitter.error).isNull();
        assertThat(cache.contains(new SearchOptions("alpha:A2", 0, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS))).isFalse();
    }

    @Test
    void storedResultsCostNoSearchBudget() {
        ReachabilityService service = serviceWithBudgetForOneBigSearch(GtfsTestFixtures.reachabilityCache(gtfs));
        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 5), null,
                new RecordingEmitter());

        RecordingEmitter repeat = new RecordingEmitter();
        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 5), null, repeat);
        RecordingEmitter fewerTransfers = new RecordingEmitter();
        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 1), null, fewerTransfers);

        assertThat(repeat.done().get("total")).isEqualTo(repeat.streamedStopIds().size());
        assertThat(fewerTransfers.done().get("total")).isEqualTo(fewerTransfers.streamedStopIds().size());
        assertThat(service.journey(VISITOR, streamRequest("alpha:A1", 5), "alpha:A2")).isPresent();
    }

    @Test
    void adminSearchesAreNeverRateLimited() {
        ReachabilityService service = serviceWithBudgetForOneBigSearch(GtfsTestFixtures.reachabilityCache(gtfs));
        SearchAdmission.Client admin = new SearchAdmission.Client(VISITOR.ip(), true);
        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 5), null,
                new RecordingEmitter());

        RecordingEmitter emitter = new RecordingEmitter();
        service.calculateReachabilityStreaming(admin, streamRequest("alpha:A2", 5), null, emitter);

        assertThat(emitter.done().get("total")).isEqualTo(emitter.streamedStopIds().size());
    }

    @Test
    void streamThatRunsOutOfMemorySendsAnErrorAndFreesItsPermit() {
        ReachabilityService service = serviceWithGate(GtfsTestFixtures.reachabilityCache(gtfs),
                GtfsTestFixtures.gate(1, 0), NativeReachabilitySearch.NO_DEADLINE);
        FailingStationsEmitter emitter = new FailingStationsEmitter(() -> {
            throw new OutOfMemoryError("Java heap space");
        });

        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 3), null, emitter);

        assertThat(emitter.texts).anyMatch(text -> text.contains("event:error"));
        assertThat(emitter.completed).isTrue();
        assertThat(emitter.error).isNull();
        RecordingEmitter next = new RecordingEmitter();
        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 3), null, next);
        assertThat(next.error).isNull();
        assertThat(next.done().get("total")).isEqualTo(next.streamedStopIds().size());
    }

    @Test
    void streamPastTheSearchDeadlineSendsAnErrorStoresNothingAndFreesItsPermit() {
        SearchGate gate = GtfsTestFixtures.gate(1, 0);
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(gtfs);
        ReachabilityService service = serviceWithGate(cache, gate, Duration.ZERO);
        RecordingEmitter emitter = new RecordingEmitter();

        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 3), null, emitter);

        assertThat(emitter.searchError()).extracting(SearchError::getReason, SearchError::getWaitSeconds)
                .containsExactly("TOO_SLOW", null);
        assertThat(emitter.completed).isTrue();
        assertThat(emitter.error).isNull();
        assertThat(cache.contains(new SearchOptions("alpha:A1", 3, 0, 180, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS))).isFalse();
        assertThat(gate.runIfFree(() -> true)).isPresent();
    }

    @Test
    void journeyPastTheSearchDeadlineIsRefusedAndFreesItsPermit() {
        SearchGate gate = GtfsTestFixtures.gate(1, 0);
        ReachabilityService service = serviceWithGate(GtfsTestFixtures.reachabilityCache(gtfs), gate, Duration.ZERO);

        assertThatThrownBy(() -> service.journey(VISITOR, streamRequest("alpha:A1", 3), "beta:B2"))
                .isInstanceOfSatisfying(SearchRefusal.class, refusal -> assertThat(refusal.getStatusCode().value())
                        .isEqualTo(SERVICE_UNAVAILABLE));
        assertThat(gate.runIfFree(() -> true)).isPresent();
    }

    @Test
    void streamThatFailsUnexpectedlySendsAGenericErrorWithoutTheExceptionText() {
        ReachabilityService service = service(gtfs);
        // Not an IllegalStateException: from a send, that means the client is gone
        FailingStationsEmitter emitter = new FailingStationsEmitter(() -> {
            throw new IllegalArgumentException("Journey too long for the search: -36 minutes");
        });

        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 1), null, emitter);

        assertThat(emitter.texts).anyMatch(text -> text.contains("event:error"));
        assertThat(emitter.texts).noneMatch(text -> text.contains("-36 minutes"));
        assertThat(emitter.completed).isTrue();
        assertThat(emitter.error).isNull();
    }

    @Test
    void journeyToAStationOutOfReachOrToTheStartIsEmpty() {
        ReachabilityService service = service(gtfs);
        SearchRequest request = request("alpha:A1", 0, 0, 180, null);

        assertThat(service.journey(VISITOR, request, "beta:B2")).isEmpty();
        assertThat(service.journey(VISITOR, request, "alpha:A1")).isEmpty();
    }

    private static List<Integer> weekdaysOf(ReachableStation station) {
        return station.getRunningDays().getWeekdays();
    }

    /** Captures every sent SSE event and how the stream ended instead of writing them to a response. */
    private static class RecordingEmitter extends SseEmitter {
        final List<Object> payloads = new ArrayList<>();
        final List<String> texts = new ArrayList<>();
        boolean completed;
        Throwable error;

        @Override
        public void send(SseEventBuilder event) {
            List<Object> data = event.build().stream().map(DataWithMediaType::getData).toList();
            data.stream().filter(item -> !(item instanceof String)).forEach(payloads::add);
            texts.add(text(data));
        }

        @Override
        public void complete() {
            completed = true;
        }

        @Override
        public void completeWithError(Throwable ex) {
            error = ex;
        }

        List<ReachableStationSummary> streamedStations() {
            return payloads.stream()
                    .filter(FoundStations.class::isInstance).map(FoundStations.class::cast)
                    .flatMap(found -> found.getOthers().stream())
                    .toList();
        }

        List<String> streamedStopIds() {
            return streamedStations().stream().map(ReachableStationSummary::getStopId).toList();
        }

        SearchError searchError() {
            return payloads.stream()
                    .filter(SearchError.class::isInstance).map(SearchError.class::cast)
                    .findFirst().orElseThrow();
        }

        Map<?, ?> done() {
            return payloads.stream()
                    .filter(Map.class::isInstance).map(Map.class::cast)
                    .findFirst().orElseThrow();
        }
    }

    /** Sending the first stations runs failure, which throws as a failing search would. */
    private static class FailingStationsEmitter extends RecordingEmitter {
        private final Runnable failure;

        FailingStationsEmitter(Runnable failure) {
            this.failure = failure;
        }

        @Override
        public void send(SseEventBuilder event) {
            if (sendsStations(event)) failure.run();
            super.send(event);
        }
    }

    private static boolean sendsStations(SseEmitter.SseEventBuilder event) {
        return text(event.build().stream().map(ResponseBodyEmitter.DataWithMediaType::getData).toList())
                .contains("event:stations");
    }

    // The SSE framing of an event: its name, id and comment lines, without the data objects
    private static String text(List<Object> eventData) {
        return eventData.stream().filter(String.class::isInstance).map(String.class::cast)
                .collect(Collectors.joining());
    }

    /** A client that closed the page while its search ran: sending it stations fails. */
    private static class GoneClientEmitter extends SseEmitter {
        int sendAttempts;

        @Override
        public void send(SseEventBuilder event) throws IOException {
            if (!sendsStations(event)) return;
            sendAttempts++;
            throw new IOException("Broken pipe");
        }
    }

    /** A client that stops reading: sending it stations waits, as a write to its full socket would, until it reads. */
    private static class StalledClientEmitter extends RecordingEmitter {
        final CountDownLatch firstSendWaits = new CountDownLatch(1);
        final CountDownLatch reading = new CountDownLatch(1);

        @Override
        public void send(SseEventBuilder event) {
            if (!sendsStations(event)) {
                super.send(event);
                return;
            }
            firstSendWaits.countDown();
            try {
                reading.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            super.send(event);
        }
    }

    private static SearchRequest streamRequest(String start, int maxTransfers) {
        return request(start, maxTransfers, 0, 180, null);
    }

    private static SearchRequest request(String start, int maxTransfers, int minTransferMins,
                                               int maxTransferMins, Double maxJourneyHours) {
        return new SearchRequest(start, maxTransfers, minTransferMins, maxTransferMins, maxJourneyHours, null, null);
    }

    // A clock that stands still, so the budget never refills during the test
    private ReachabilityService serviceWithBudgetForOneBigSearch(ReachabilityCache cache) {
        return GtfsTestFixtures.reachabilityService(gtfs, cache,
                new SearchRateLimiter(BIG_SEARCH_COST, 1, () -> 0L));
    }

    private static ReachabilityService serviceWithGate(ReachabilityCache cache, SearchGate gate, Duration deadline) {
        return GtfsTestFixtures.reachabilityService(gtfs, cache, GtfsTestFixtures.admission(gtfs, cache, gate,
                GtfsTestFixtures.unlimitedRateLimiter(), deadline));
    }

    // The search never waits for a send, so a failed one stops it only once the failure is known. Sent on the search
    // thread, it is known by the next round; in the app a fixture search's rounds would outrun the send
    private static ReachabilityService serviceSendingOnTheSearchThread(ReachabilityCache cache, SearchGate gate) {
        return GtfsTestFixtures.reachabilityService(gtfs, cache, GtfsTestFixtures.admission(gtfs, cache, gate,
                GtfsTestFixtures.unlimitedRateLimiter(), NativeReachabilitySearch.NO_DEADLINE), Runnable::run);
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
        assertThat(new JourneyLegBuilder().toSummary(result.served(), "alpha:A2", path, NetworkMode.LIVE))
                .map(ReachableStationSummary::getStopName).contains("Alpha North");
    }
}

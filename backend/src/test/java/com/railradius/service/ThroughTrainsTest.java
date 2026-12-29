package com.railradius.service;

import com.railradius.service.SearchRequestValidator.SearchRequest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Trains that feeds cut in parts, on phi and chi (a border between them), psi (in-seat transfers; its numbers join
 * nothing) and testlines (regional lines of a country where they need the feed's block).
 */
class ThroughTrainsTest {

    @TempDir
    static Path tempDir;

    // No test changes it
    private static TransitGraph graph;

    @BeforeAll
    static void load() throws IOException {
        graph = GtfsTestFixtures.load(tempDir, "phi", "chi", "psi", "testlines");
    }

    @Test
    void aTrainCutAtTheBorderRunsThroughOnTheDaysOfBothParts() {
        assertThat(trips("phi:PH1+chi:CH1")).containsExactly(
                "Phi West 08:00 > Phi Border 09:00/09:02 > Chi Middle 10:00/10:01 > Chi East 11:00");
        assertThat(weekdays("phi:PH1+chi:CH1")).containsExactlyInAnyOrder(DayOfWeek.MONDAY, DayOfWeek.TUESDAY,
                DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY);
    }

    @Test
    void aPartKeepsTheDaysTheOtherDoesNotRun() {
        assertThat(weekdays("phi:PH1")).containsExactlyInAnyOrder(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);
        assertThat(trips("chi:CH1")).isEmpty();
    }

    @Test
    void aTrainCutTwiceIsOneTrain() {
        assertThat(trips("phi:PH2+chi:CH2a+chi:CH2b")).containsExactly(
                "Phi West 12:00 > Phi Border 13:00/13:04 > Chi Middle 14:00/14:03 > Chi East 15:00");
        assertThat(trips("phi:PH2")).isEmpty();
        assertThat(trips("chi:CH2a")).isEmpty();
        assertThat(trips("chi:CH2b")).isEmpty();
    }

    @Test
    void partsThatOverlapAroundTheBorderAreOneTrain() {
        assertThat(trips("phi:PH3+chi:CH3")).containsExactly(
                "Phi West 16:00 > Phi Border 17:00/17:02 > Phi Gate 17:31/17:33 > Chi Middle 18:00");
        assertThat(trips("phi:PH3")).isEmpty();
        assertThat(trips("chi:CH3")).isEmpty();
    }

    @Test
    void aNumberThatLeavesTwiceIsALinesAndJoinsNothing() {
        assertThat(tripIds()).contains("phi:PH4", "chi:CH4a", "chi:CH4b");
    }

    @Test
    void partsUnderTheNumberOfAnotherTrainThatPassesAreItsConnections() {
        assertThat(tripIds()).contains("phi:PH16", "chi:CH18", "chi:CH19");
    }

    @Test
    void aTrainThatTurnsRoundIsOneTrainOnlyUnderOneNumber() {
        assertThat(tripIds()).contains("psi:PS21", "psi:PS22", "psi:PS23+psi:PS24");
    }

    @Test
    void aTrainThatGoesBackIsNotJoined() {
        assertThat(tripIds()).contains("phi:PH5", "phi:PH5b", "psi:PS5", "psi:PS6");
        // By another line, to a station near its start
        assertThat(tripIds()).contains("phi:PH8", "chi:CH8");
    }

    @Test
    void aTrainCutAtMidnightRunsOnTheDayItsFirstPartLeaves() {
        assertThat(trips("phi:PH6+chi:CH6")).containsExactly(
                "Phi West 23:00 > Phi Border 23:50/24:05 > Chi Middle 25:00");
        assertThat(weekdays("phi:PH6+chi:CH6")).containsExactly(DayOfWeek.FRIDAY);
        assertThat(tripIds()).doesNotContain("phi:PH6", "chi:CH6");
    }

    @Test
    void partsThatShareOnlyAFewDaysStayApart() {
        assertThat(tripIds()).contains("phi:PH7", "chi:CH7").doesNotContain("phi:PH7+chi:CH7");
    }

    @Test
    void partsThatWaitLongerThanATrainStopsAreTwoTrains() {
        assertThat(tripIds()).contains("phi:PH9", "chi:CH9");
    }

    // Its twin on Saturdays has the same times, but no in-seat transfer
    @Test
    void anInSeatTransferHoldsOnTheDaysOfTheTripsItNames() {
        assertThat(weekdays("chi:CH10a+chi:CH11")).containsExactlyInAnyOrder(DayOfWeek.MONDAY, DayOfWeek.TUESDAY,
                DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY);
        assertThat(weekdays("chi:CH10a")).containsExactly(DayOfWeek.SATURDAY);
    }

    @Test
    void whereTwoPartsMeetPassengersLeaveAsTheFirstAllowsAndBoardAsTheSecondDoes() {
        EventAccess access = graph.served().store().access();

        // PS1 may not be boarded at its end, nor PS2 left at its start
        assertThat(access.mayAlight(secondStop("psi:PS1+psi:PS2"))).isTrue();
        assertThat(access.mayBoard(secondStop("psi:PS1+psi:PS2"))).isTrue();
        // PS7 lets nobody off at its end
        assertThat(access.mayAlight(secondStop("psi:PS7+psi:PS8"))).isFalse();
        assertThat(access.mayBoard(secondStop("psi:PS7+psi:PS8"))).isTrue();
    }

    // Two trains coupled up to the border, with the same stations and times there, and a third trip without a number
    @Test
    void trainsCoupledOnTheirFirstStretchEachRunOnToTheirOwnEnd() {
        assertThat(trips("phi:PH13+chi:CH13")).containsExactly(
                "Phi West 03:00 > Phi Border 04:00/04:05 > Chi Middle 05:00");
        assertThat(trips("phi:PH14+chi:CH14")).containsExactly(
                "Phi West 03:00 > Phi Border 04:00/04:05 > Chi East 05:30");
        assertThat(tripIds()).doesNotContain("phi:PH13", "phi:PH14", "phi:PH15", "chi:CH13", "chi:CH14");
    }

    // The feed keeps passengers of both coupled trains seated in the one that goes on
    @Test
    void ofTwoJoinedTrainsAlikeTheOneThatKeepsItsNumberIsShown() {
        assertThat(tripIds()).contains("chi:CH16+chi:CH17").doesNotContain("chi:CH15+chi:CH17");
        assertThat(info("chi:CH16+chi:CH17").orElseThrow().trainNumber()).contains("912").doesNotContain("911");
    }

    @Test
    void tripsWithAnInSeatTransferAreOneTrainWhateverTheirNumbers() {
        assertThat(trips("psi:PS1+psi:PS2")).containsExactly("Psi A 08:00 > Psi B 08:30/08:32 > Psi C 09:00");
        assertThat(tripIds()).contains("psi:PS3", "psi:PS4");
    }

    @Test
    void theNumbersOfAFeedThatIsNotListedJoinNothing() {
        assertThat(tripIds()).contains("psi:PS11", "psi:PS12", "psi:PS13", "psi:PS14");
    }

    @Test
    void partsOfOneRegionalLineAreJoinedOnlyWhereTheFeedConfirmsThem() {
        assertThat(tripIds()).contains("testlines:TL1", "testlines:TL2", "testlines:TL5", "testlines:TL6",
                "testlines:TL13", "testlines:TL14");
        // The same block, and an in-seat transfer
        assertThat(tripIds()).contains("testlines:TL3+testlines:TL4", "testlines:TL11+testlines:TL12",
                "testlines:TL15+testlines:TL16");
    }

    @Test
    void partsOfTwoLinesOrOfTwoRailwaysAcrossTheBorderNeedNoBlock() {
        assertThat(tripIds()).contains("testlines:TL7+testlines:TL8", "testlines:TL9+testlines:TL10");
        // One railway's line that leaves the country may end at the cut where the feed knows no block
        assertThat(tripIds()).contains("testlines:TL17", "testlines:TL18", "testlines:TL19+testlines:TL20",
                "testlines:TL21+testlines:TL22");
    }

    @Test
    void aJoinedTrainShowsItsNumberItsLastDirectionAndBothOperators() {
        assertThat(info("phi:PH1+chi:CH1")).contains(new TripInfo("EC 100", "Chi East", "Phi Rail / Chi Trains"));
        assertThat(info("psi:PS1+psi:PS2")).contains(new TripInfo("S 1011 / R 7022", "Psi C", "Psi Rail",
                List.of(new TripInfo.EarlierHeadsign(8 * 3600 + 30 * 60, "Psi B"))));
    }

    @Test
    void aTrainJoinedFromTwoLinesShowsBoth() {
        TimetableStore store = graph.served().store();

        assertThat(store.routeName(tripsOf("psi:PS1+psi:PS2").findFirst().orElseThrow())).contains("S1 / R7");
        assertThat(store.routeName(tripsOf("testlines:TL3+testlines:TL4").findFirst().orElseThrow())).contains("RB1");
    }

    @Test
    void aRideThatEndsBeforeTheTrainGoesOnAsAnotherShowsItsOwnDirection() {
        assertThat(headsign("psi:PSA", "psi:PSB")).isEqualTo("Psi B");
        assertThat(headsign("psi:PSA", "psi:PSC")).isEqualTo("Psi C");
    }

    private String headsign(String fromId, String toId) {
        SearchRequest request = new SearchRequest(fromId, 0, 0, 180, null, null, null);
        return GtfsTestFixtures.reachabilityService(graph).journey(GtfsTestFixtures.VISITOR, request, toId)
                .orElseThrow().getLegs().getFirst().getHeadsign();
    }

    @Test
    void aJoinedTrainIsReachedWithoutAChange() {
        CompactResult result = GtfsTestFixtures.liveResult(graph, "phi:PW", 0);

        assertThat(GtfsTestFixtures.journeys(result)).containsKey("chi:CE");
    }

    private Optional<TripInfo> info(String tripId) {
        return GtfsTestFixtures.tripInfo(graph.served(), tripId);
    }

    private Set<String> tripIds() {
        TimetableStore store = graph.served().store();
        return IntStream.range(0, store.tripCount()).mapToObj(store::tripId).collect(Collectors.toSet());
    }

    private IntStream tripsOf(String tripId) {
        return GtfsTestFixtures.tripsOf(graph.served().store(), tripId);
    }

    private int secondStop(String tripId) {
        return graph.served().store().firstEvent(tripsOf(tripId).findFirst().orElseThrow()) + 1;
    }

    private Set<DayOfWeek> weekdays(String tripId) {
        TimetableStore store = graph.served().store();
        return tripsOf(tripId).boxed().flatMap(trip -> store.dayPatterns().days(store.dayPattern(trip)).epochDays()
                .mapToObj(day -> LocalDate.ofEpochDay(day).getDayOfWeek())).collect(Collectors.toSet());
    }

    /** "A 08:00 > B 09:00/09:02 > C 10:00" for each store trip with this ID. */
    private List<String> trips(String tripId) {
        TimetableStore store = graph.served().store();
        return tripsOf(tripId).mapToObj(trip -> {
            List<String> stops = new ArrayList<>();
            for (int event = store.firstEvent(trip); event < store.endEvent(trip); event++) {
                String times = IntStream.of(store.arrivalSeconds(event), store.departureSeconds(event))
                        .filter(seconds -> seconds != TimetableStore.NO_LEG)
                        .mapToObj(seconds -> String.format("%02d:%02d", seconds / 3600, seconds / 60 % 60))
                        .collect(Collectors.joining("/"));
                stops.add(graph.getStation(store.stations().id(store.station(event))).getName() + " " + times);
            }
            return String.join(" > ", stops);
        }).toList();
    }
}

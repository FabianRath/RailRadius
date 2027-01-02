package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.service.MergedTrips.Trip;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * The limits of joining cut trains, to the minute and the station. Trips are of phi and chi, whose numbers join parts
 * ({@code train-number-feeds.txt} of the tests). A trip is written "A 8:00, B 9:00/9:02, C 10:00"; a station stands on
 * a line from west to east, at {@code KILOMETERS} from its start.
 */
class ThroughTrainLinksTest {

    private static final String NAMES = "ABCDEFGHIJKL";
    private static final int[] KILOMETERS = {0, 100, 200, 300, 400, 500, 600, 700, 800, 900, 60, 45};
    private static final double KILOMETERS_PER_DEGREE = 111.32;

    private final RailNetwork network = new RailNetwork();
    private final TripColumns columns = new TripColumns();
    private final List<Trip> trips = new ArrayList<>();

    @Test
    void aTrainStopsUpTo45MinutesWhereItIsCut() {
        trip("phi:1", "100", "A 8:00, B 9:00");
        trip("chi:1", "100", "B 9:45, C 11:00");
        trip("phi:2", "200", "A 8:00, B 9:00");
        trip("chi:2", "200", "B 9:46, C 11:00");

        assertThat(links()).containsExactly("phi:1>chi:1");
    }

    // The night train Berlin-Wien stands in Břeclav from 3:52 to 5:49
    @Test
    void aNightTrainOfOneFeedStopsUpToTwoHours() {
        trip("phi:1", "100", "A 23:00, B 25:00");
        trip("phi:2", "100", "B 3:00, C 4:00");
        trip("phi:3", "200", "A 23:00, B 25:00");
        trip("phi:4", "200", "B 3:01, C 4:00");
        trip("phi:5", "300", "A 23:00, B 29:00");
        trip("phi:6", "300", "B 6:00, C 7:00");
        trip("phi:7", "400", "A 23:00, B 25:00");
        trip("chi:1", "400", "B 3:00, C 4:00");

        assertThat(links()).containsExactly("phi:1>phi:2");
    }

    @Test
    void anInSeatTransferMayTakeThreeHours() {
        Trip first = trip("phi:1", "100", "A 8:00, B 9:00");
        Trip second = trip("chi:1", "200", "B 12:00, C 13:00");
        Trip later = trip("chi:2", "300", "B 12:01, D 13:00");

        assertThat(found(seat(first, second, second.days()), seat(first, later, later.days())))
                .extracting(link -> trips.get(link.to()).tripId()).containsExactly("chi:1");
    }

    // F and G are next to each other in the tests' through-places.txt, E and F are not
    @Test
    void partsThatMeetBetweenTwoListedStationsAreOneTrainEitherWay() {
        trip("phi:1", "100", "A 8:00, F 9:00");
        trip("chi:1", "100", "G 9:10, H 10:00");
        trip("chi:2", "200", "I 8:00, G 9:00");
        trip("phi:2", "200", "F 9:05, B 10:00");
        trip("phi:3", "300", "A 8:00, F 9:00");
        trip("chi:3", "300", "G 9:11, H 10:00");
        trip("phi:4", "400", "A 8:00, E 9:00");
        trip("chi:4", "400", "F 9:05, H 10:00");

        assertThat(links()).containsExactlyInAnyOrder("phi:1>chi:1", "chi:2>phi:2");
    }

    // phi:2 is another feed's part from F on, so on its days the train is not chi:1 too
    @Test
    void whereAnotherPartStartsAtTheLastStationTheTrainGoesOnWithThat() {
        trip("phi:1", "100", "A 8:00, F 9:00", days(0, 20));
        trip("phi:2", "100", "F 9:01, G 9:08, H 10:00", days(0, 5));
        trip("chi:1", "100", "G 9:08, H 10:00", days(0, 20));

        assertThat(found()).extracting(link -> trips.get(link.to()).tripId(), link -> link.days().dayCount())
                .containsExactlyInAnyOrder(tuple("phi:2", 5), tuple("chi:1", 15));
    }

    @Test
    void partsOfATrainThatAnotherFeedHasWholeStayApartOnItsDays() {
        trip("phi:1", "100", "A 8:00, F 9:00", days(0, 20));
        trip("phi:2", "100", "G 9:08, H 10:00", days(0, 20));
        trip("chi:1", "100", "A 8:00, F 9:00/9:01, G 9:07/9:08, H 10:00", days(0, 5));

        assertThat(found()).extracting(link -> trips.get(link.to()).tripId(), link -> link.days().dayCount())
                .containsExactly(tuple("phi:2", 15));
    }

    // Neither part says when the train leaves F or reaches G
    @Test
    void aTrainJoinedBetweenTwoStationsCallsAtBoth() {
        trip("phi:1", "100", "A 8:00, B 8:30, F 9:00");
        trip("chi:1", "100", "G 9:08, H 10:00");

        Trip train = joined().getFirst();

        assertThat(train.tripId()).isEqualTo("phi:1+chi:1");
        assertThat(IntStream.range(0, train.stopCount())
                .mapToObj(stop -> network.station(train.station(stop)).getName()))
                .containsExactly("A", "B", "F", "G", "H");
        assertThat(train.departureSeconds(2)).isEqualTo(seconds("9:00", 1));
        assertThat(train.arrivalSeconds(3)).isEqualTo(seconds("9:08", 0));
        assertThat(train.departureSeconds(3)).isEqualTo(seconds("9:08", 1));
    }

    @Test
    void departuresTenMinutesApartMeanOneTrainAndElevenTwo() {
        trip("phi:1", "100", "A 8:00, B 9:00");
        trip("chi:1", "100", "B 9:05, C 10:00");
        trip("chi:2", "100", "B 9:15, C 10:10");
        trip("phi:2", "200", "A 8:00, B 9:00");
        trip("chi:3", "200", "B 9:05, C 10:00");
        trip("chi:4", "200", "B 9:16, C 10:11");

        assertThat(links()).containsExactlyInAnyOrder("phi:1>chi:1", "phi:1>chi:2");
    }

    @Test
    void arrivalsTenMinutesApartMeanOneTrainAndElevenTwo() {
        trip("phi:1", "100", "A 7:55, B 8:50");
        trip("phi:2", "100", "A 8:05, B 9:00");
        trip("chi:1", "100", "B 9:05, C 10:00");
        trip("phi:3", "200", "A 7:54, B 8:49");
        trip("phi:4", "200", "A 8:05, B 9:00");
        trip("chi:2", "200", "B 9:05, C 10:00");

        assertThat(links()).containsExactlyInAnyOrder("phi:1>chi:1", "phi:2>chi:1");
    }

    @Test
    void aLaterTrainOfSomeDaysLeavesTheOtherDaysJoined() {
        trip("phi:1", "100", "A 8:00, B 9:00");
        trip("chi:1", "100", "B 9:02, C 10:00", days(0, 20));
        trip("chi:2", "100", "B 9:32, C 10:30", days(0, 3));

        assertThat(found()).extracting(link -> trips.get(link.to()).tripId(), link -> link.days().dayCount())
                .containsExactly(tuple("chi:1", 17));
    }

    @Test
    void anOverlappingPartMayDifferByTwoMinutesAtEitherSharedStation() {
        trip("phi:1", "100", "A 8:00, B 9:00, C 10:00");
        trip("chi:1", "100", "B 9:02, C 9:58, D 11:00");
        trip("phi:2", "200", "A 8:00, B 9:00, C 10:00");
        trip("chi:2", "200", "B 8:58, C 10:02, D 11:00");
        trip("phi:3", "300", "A 8:00, B 9:00, C 10:00");
        trip("chi:3", "300", "B 9:03, C 10:00, D 11:00");
        trip("phi:4", "400", "A 8:00, B 9:00, C 10:00");
        trip("chi:4", "400", "B 9:00, C 10:03, D 11:00");
        trip("phi:5", "500", "A 8:00, B 9:00, C 10:00");
        trip("chi:5", "500", "B 8:57, C 10:00, D 11:00");

        assertThat(links()).containsExactlyInAnyOrder("phi:1>chi:1", "phi:2>chi:2");
    }

    @Test
    void overlappingPartsAreOneTrainOnlyOnTheDaysBothRun() {
        trip("phi:1", "100", "A 8:00, B 9:00, C 10:00", days(0, 20));
        trip("chi:1", "100", "B 9:00, C 10:00, D 11:00", days(0, 17));

        assertThat(found()).extracting(link -> link.days().dayCount()).containsExactly(17);
    }

    @Test
    void aCutTrainOfFewerDaysThanItsFeedsAskIsNotJoined() {
        trip("phi:1", "100", "A 8:00, B 9:00", days(0, 4), 8);
        trip("chi:1", "100", "B 9:05, C 10:00", days(0, 4), 8);

        assertThat(links()).isEmpty();
    }

    // Else the shorter and the longer copy of one train would make a second train of it
    @Test
    void aPartThatEndsWhereTheOtherDoesOrStartsWithItIsNotAnOverlap() {
        trip("phi:1", "100", "A 8:00, B 9:00, C 10:00");
        trip("chi:1", "100", "B 9:00, C 10:00");
        trip("phi:2", "200", "A 8:00, B 9:00, C 10:00");
        trip("chi:2", "200", "A 8:00, B 9:00, C 10:00, D 11:00");

        assertThat(links()).isEmpty();
    }

    @Test
    void betweenTheSharedStationsTheFeedWithMoreStopsHasTheTrain() {
        trip("phi:1", "100", "A 8:00, B 9:00, C 9:30, D 10:00");
        trip("chi:1", "100", "B 9:00, D 10:00, E 11:00");
        trip("phi:2", "200", "A 8:00, B 9:00, D 10:00");
        trip("chi:2", "200", "B 9:00, C 9:30, D 10:00, E 11:00");
        trip("phi:3", "300", "A 8:00, B 9:00, D 10:00");
        trip("chi:3", "300", "B 9:00, D 10:00, E 11:00");

        assertThat(found()).extracting(link -> trips.get(link.from()).tripId(), ThroughTrainLinks.Link::keptStops,
                ThroughTrainLinks.Link::joinStop)
                .containsExactlyInAnyOrder(tuple("phi:1", 4, 1), tuple("phi:2", 2, 0), tuple("phi:3", 2, 0));
    }

    // A third of the shorter part's stations may be passed again: 2 of 6, and of 3 only 1
    @Test
    void aTrainMayPassAThirdOfItsShorterPartAgain() {
        trip("phi:1", "100", "A 8:00, B 8:10, C 8:20, D 8:30, E 8:40, F 8:50, G 9:00");
        trip("chi:1", "100", "G 9:05, F 9:15, E 9:25, K 9:35, H 9:45, I 9:55, J 10:05");
        trip("phi:2", "200", "A 8:00, B 8:10, C 8:20, D 8:30, E 8:40, F 8:50, G 9:00");
        trip("chi:2", "200", "G 9:05, F 9:15, E 9:25, D 9:35, H 9:45, I 9:55, J 10:05");
        trip("phi:3", "300", "A 8:00, B 8:30, C 9:00, D 9:30");
        trip("chi:3", "300", "D 9:35, C 9:45, B 9:55, H 10:30, I 11:00, K 11:15, J 11:30");

        assertThat(links()).containsExactly("phi:1>chi:1");
    }

    @Test
    void aNumberIsAnotherTrainsWhereOnePassesWithinTenMinutesAndCallsNowhereElseOnTheWay() {
        trip("phi:1", "100", "A 8:00, B 9:00");
        trip("chi:1", "100", "B 9:05, C 10:00");
        trip("chi:2", "100", "D 8:00, B 9:14/9:15, E 10:30");
        trip("phi:2", "200", "A 8:00, B 9:00");
        trip("chi:3", "200", "B 9:05, C 10:00");
        trip("chi:4", "200", "D 8:00, B 9:15/9:16, E 10:30");
        trip("phi:3", "300", "A 8:00, B 9:00");
        trip("chi:5", "300", "B 9:05, C 10:00");
        trip("chi:6", "300", "A 8:00, B 9:00/9:05, E 10:30");

        assertThat(links()).containsExactlyInAnyOrder("phi:2>chi:3", "phi:3>chi:5");
    }

    // K is 60 km and L 45 km from A, on the way back from B, 100 km away: 0.43 and 0.29 of the way there and back
    @Test
    void aTrainThatEndsNearItsStartForTheWayItWentHasTurnedRound() {
        trip("phi:1", "100", "A 8:00, B 9:00");
        trip("chi:1", "100", "B 9:05, K 10:00");
        trip("phi:2", "200", "A 8:00, B 9:00");
        trip("chi:2", "200", "B 9:05, L 10:00");

        assertThat(links()).containsExactly("phi:1>chi:1");
    }

    // The same 0.43 as above
    @Test
    void anInSeatTransferIntoAnotherTrainMustLeadFurtherFromTheStart() {
        Trip first = trip("phi:1", "100", "A 8:00, B 9:00");
        Trip other = trip("chi:1", "200", "B 9:05, K 10:00");
        Trip same = trip("chi:2", "100", "B 9:05, K 10:00");

        assertThat(found(seat(first, other, other.days()), seat(first, same, same.days())))
                .extracting(link -> trips.get(link.to()).tripId()).containsOnly("chi:2");
    }

    @Test
    void aSeatTransferIsFollowedOnlyWhereTheSecondTripStartsWhereTheFirstEnds() {
        Trip first = trip("phi:1", "100", "A 8:00, B 9:00");
        Trip elsewhere = trip("chi:1", "200", "C 9:05, D 10:00");

        assertThat(found(seat(first, elsewhere, ServiceDays.EVERY_DAY))).isEmpty();
    }

    @Test
    void aSeatTransferHoldsOnTheDaysOfTheSecondTripItNames() {
        Trip first = trip("phi:1", "100", "A 8:00, B 9:00");
        Trip second = trip("chi:1", "200", "B 9:05, C 10:00");

        assertThat(found(seat(first, second, days(0, 5)))).extracting(link -> link.days().dayCount())
                .containsExactly(5);
    }

    // The in-seat transfer names 5 days, the numbers all 20
    @Test
    void aLinkThatTwoRulesFindHoldsOnTheDaysOfBoth() {
        Trip first = trip("phi:1", "100", "A 8:00, B 9:00", days(0, 20));
        Trip second = trip("chi:1", "100", "B 9:05, C 10:00", days(0, 20));

        assertThat(found(seat(first, second, days(0, 5)))).extracting(link -> link.days().dayCount())
                .containsExactly(20);
    }

    @Test
    void aPartThatLeavesAfterMidnightOfTheDayAfterItIsReachedIsNotJoined() {
        trip("phi:1", "100", "A 0:10, B 0:50");
        trip("chi:1", "100", "B 25:00, C 26:00");
        trip("phi:2", "200", "A 0:10, B 0:50, C 2:00");
        trip("chi:2", "200", "B 24:50, C 26:00, D 27:00");

        assertThat(links()).isEmpty();
    }

    @Test
    void aTheoreticalPartIsNotJoinedToALiveOne() {
        trip("phi:1", "100", "A 8:00, B 9:00");
        theoretical("chi:1", "100", "B 9:05, C 10:00");
        trip("phi:2", "200", "A 8:00, B 9:00, C 10:00");
        theoretical("chi:2", "200", "B 9:00, C 10:00, D 11:00");

        assertThat(links()).isEmpty();
    }

    // The same cut twice, on 4 days each: together 8, which a feed that asks for 8 gets
    @Test
    void aCutTrainRunsOftenEnoughByAllItsLinksTogether() {
        trip("phi:1", "100", "A 8:00, B 9:00", days(0, 4), 8);
        trip("chi:1", "100", "B 9:05, C 10:00", days(0, 4), 8);
        trip("phi:2", "100", "A 8:00, B 9:00", days(4, 4), 8);
        trip("chi:2", "100", "B 9:05, D 10:00", days(4, 4), 8);

        assertThat(links()).hasSize(2);
    }

    @Test
    void aCutTrainIsAsRareAsTheMoreLenientOfItsFeedsAllows() {
        trip("phi:1", "100", "A 8:00, B 9:00", days(0, 5), 8);
        trip("chi:1", "100", "B 9:05, C 10:00", days(0, 5), 4);

        assertThat(links()).hasSize(1);
    }

    @Test
    void aTrainIsJoinedFromAtMostEightPartsAndTheNinthStillRuns() {
        for (int part = 0; part < 9; part++) {
            trip("phi:" + part, "100", "%s %d:05, %s %d:00".formatted(NAMES.charAt(part), 8 + part,
                    NAMES.charAt(part + 1), 9 + part));
        }

        assertThat(joined()).extracting(Trip::tripId)
                .containsExactlyInAnyOrder("phi:0+phi:1+phi:2+phi:3+phi:4+phi:5+phi:6+phi:7", "phi:8");
    }

    // Three midnights: the fourth part is three days after the first left
    @Test
    void aTrainCutAfterSeveralMidnightsKeepsCountingItsDays() {
        trip("phi:1", "100", "A 23:00, B 23:50", days(0, 10));
        trip("chi:1", "100", "B 0:10, C 23:50", days(1, 10));
        trip("phi:2", "100", "C 0:10, D 23:50", days(2, 10));
        trip("chi:2", "100", "D 0:10, E 1:00", days(3, 10));

        List<Trip> joined = joined();

        assertThat(joined).extracting(Trip::tripId).containsExactly("phi:1+chi:1+phi:2+chi:2");
        assertThat(joined.getFirst().days().dayCount()).isEqualTo(10);
        assertThat(joined.getFirst().lastArrivalSeconds()).isEqualTo(73 * 3600);
    }

    @Test
    void aLaterPartOfTwoTrainsRunsAloneOnNeithersDays() {
        trip("phi:1", "100", "A 8:00, B 9:00", days(0, 10));
        trip("phi:2", "100", "A 8:00, B 9:00", days(10, 10));
        trip("chi:1", "100", "B 9:05, C 10:00", days(0, 20));

        assertThat(joined()).extracting(Trip::tripId)
                .containsExactly("phi:1+chi:1", "phi:2+chi:1");
    }

    @Test
    void aLineAbroadNeedsABlockOnlyInAFeedThatGivesThemAndWhereItIsCutInItsCountry() {
        trip("phi:1", "100", "A 8:00, B 9:00");
        trip("phi:2", "100", "B 9:05, C 10:00");
        trip("testlines:1", "200", "D 8:00, E 9:00");
        trip("testlines:2", "200", "E 9:05, F 10:00");
        trip("testlines:3", "300", "G 8:00, H 9:00");
        trip("testlines:4", "300", "H 9:05, I 10:00");
        network.stations().forEach(station -> station.setCountry("ABDEG".contains(station.getName()) ? "KA" : "LA"));

        // 1 and 2 are cut in the country, 3 and 4 behind its border
        assertThat(links()).containsExactlyInAnyOrder("phi:1>phi:2", "testlines:3>testlines:4");
    }

    // Only a listed country's lines need it
    @Test
    void partsOfOneLineElsewhereNeedNoBlock() {
        trip("phi:1", "100", "A 8:00, B 9:00");
        trip("chi:1", "100", "B 9:05, C 10:00");
        network.stations().forEach(station -> station.setCountry("FR"));

        assertThat(links()).containsExactly("phi:1>chi:1");
    }

    @Test
    void aTripThatNeverRunsIsKeptAsItIs() {
        trip("phi:1", "100", "A 8:00, B 9:00", days(0, 0));

        assertThat(joined()).extracting(Trip::tripId)
                .containsExactly("phi:1");
    }

    @Test
    void whereTheTrainWasCutNobodyBoardsAPartThatLetsNobodyOn() {
        trip("phi:1", "100", "A 8:00, B 9:00");
        trip("chi:1", "100", "B 9:05, C 10:00", ServiceDays.EVERY_DAY, 0, StopAccess.NO_BOARDING, false);

        assertThat(joined().getFirst().access(1))
                .isEqualTo(StopAccess.NO_BOARDING);
    }

    // Its last station is where it goes on as the other train, so the direction of whoever leaves by then
    @Test
    void aPartWithoutADirectionThatStaysSeatedIntoAnotherTrainIsHeadedForItsEnd() {
        Trip first = trip("phi:1", "100", "A 8:00, B 9:00");
        Trip second = trip("chi:1", "200", "B 9:05, C 10:00");

        List<Trip> joined = joined(seat(first, second, ServiceDays.EVERY_DAY));

        assertThat(joined).extracting(Trip::tripId).containsExactly("phi:1+chi:1");
        assertThat(joined.getFirst().info().headsignUntil(9 * 3600)).isEqualTo("B");
    }

    @Test
    void aTripThatStopsTwiceAtItsFirstAndLastStationIsNotJoinedToItself() {
        trip("phi:1", "100", "A 8:00, A 8:01, B 9:00, C 10:00, C 10:01");

        assertThat(links()).isEmpty();
    }

    private List<String> links() {
        return found().stream().map(link -> trips.get(link.from()).tripId() + ">" + trips.get(link.to()).tripId())
                .toList();
    }

    private List<ThroughTrainLinks.Link> found(ThroughTrainLinks.SeatPair... seatPairs) {
        return ThroughTrainLinks.find(trips, List.of(seatPairs), network);
    }

    private List<Trip> joined(ThroughTrainLinks.SeatPair... seatPairs) {
        return ThroughTrains.joined(trips, List.of(seatPairs), network);
    }

    private ThroughTrainLinks.SeatPair seat(Trip from, Trip to, ServiceDays toDays) {
        return new ThroughTrainLinks.SeatPair(trips.indexOf(from), from.days(), trips.indexOf(to), toDays, false);
    }

    private static ServiceDays days(int first, int count) {
        BitSet days = new BitSet();
        days.set(first, first + count);
        return ServiceDays.of(days, 20_000);
    }

    private Trip trip(String id, String number, String calls) {
        return trip(id, number, calls, ServiceDays.EVERY_DAY);
    }

    private Trip trip(String id, String number, String calls, ServiceDays days) {
        return trip(id, number, calls, days, 0);
    }

    private Trip trip(String id, String number, String calls, ServiceDays days, int minRunningDays) {
        return trip(id, number, calls, days, minRunningDays, StopAccess.OPEN, false);
    }

    private void theoretical(String id, String number, String calls) {
        trip(id, number, calls, ServiceDays.EVERY_DAY, 0, StopAccess.OPEN, true);
    }

    private Trip trip(String id, String number, String calls, ServiceDays days, int minRunningDays, byte firstAccess,
                      boolean theoretical) {
        List<String[]> parsed = Arrays.stream(calls.split(", ")).map(call -> call.split(" ")).toList();
        int index = columns.add(id, new TripInfo(number, null, null), "R", null, DataQuality.EXACT.bits(theoretical, ClockPhase.TOGETHER),
                days);
        for (int i = 0; i < parsed.size(); i++) {
            columns.addStop(station(parsed.get(i)[0]),
                    i == 0 ? TimetableStore.NO_LEG : seconds(parsed.get(i)[1], 0),
                    i == parsed.size() - 1 ? TimetableStore.NO_LEG : seconds(parsed.get(i)[1], 1),
                    i == 0 ? firstAccess : StopAccess.OPEN);
        }
        Trip trip = new Trip(columns, index, minRunningDays);
        trips.add(trip);
        return trip;
    }

    /** "9:00/9:02" arrives (0) and leaves (1); "9:00" does both. Hours may pass 24. */
    private static int seconds(String times, int which) {
        String[] both = times.split("/");
        String[] time = both[Math.min(which, both.length - 1)].split(":");
        return Integer.parseInt(time[0]) * 3600 + Integer.parseInt(time[1]) * 60;
    }

    private int station(String name) {
        return network.addStationIfAbsent(Station.builder().id("x:" + name).name(name).latitude(0.0)
                .longitude(KILOMETERS[NAMES.indexOf(name)] / KILOMETERS_PER_DEGREE).build());
    }

    // The first trip leads into three that run on as one another: each call and departure of those is at 8:00
    @Test
    void tripsThatTakeNoTimeAndAreLinkedInARingEnd() {
        Trip into = trip("phi:0", "100", "D 7:00, A 8:00");
        Trip first = trip("phi:1", "100", "A 8:00, B 8:00");
        Trip second = trip("phi:2", "100", "B 8:00, C 8:00");
        Trip third = trip("phi:3", "100", "C 8:00, A 8:00");

        List<Trip> trains = ThroughTrains.joined(trips, List.of(seat(into, first, first.days()),
                seat(first, second, second.days()), seat(second, third, third.days()),
                seat(third, first, first.days())), network);

        assertThat(trains).extracting(Trip::tripId).containsExactly("phi:0+phi:1+phi:2+phi:3");
    }
}

package com.railradius.service;

import com.railradius.model.Station;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDate;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class RareTrainFilterTest {

    private static final TripInfo NO_INFO = new TripInfo(null, null, null);
    private static final int FIRST_DAY = 100;
    // Enough for a feed of a month, too few for one of a year
    private static final int DAY_COUNT = 5;

    @ParameterizedTest
    @CsvSource({
            "2026-12-24, 2027-01-02, 4", // 10 days
            "2026-12-20, 2027-01-21, 4", // 33 days
            "2026-12-22, 2027-01-31, 5", // 41 days
            "2027-01-04, 2027-02-14, 6", // 42 days
            "2026-12-14, 2027-12-11, 8"
    })
    void aTrainMustRunAsOftenAsAWeeklyOneInTheWeeksOfTheFeed(LocalDate firstDay, LocalDate lastDay,
                                                             int minRunningDays) {
        assertThat(RareTrainFilter.minRunningDays(new FeedValidity(firstDay, lastDay))).isEqualTo(minRunningDays);
    }

    @Test
    void aTrainInTwoFeedsMayBeRiddenOnIfItRunsOftenEnoughForTheShorterOne() {
        TestNetwork network = networkOfTwoFeeds();
        addTrip(network, "long:T", List.of("x:A", "x:B", "x:C"), 0);
        addTrip(network, "short:T", List.of("x:A", "x:B", "x:C"), 0);

        assertThatOneTrainRunsThroughB(network, "long:T");
    }

    @Test
    void aTrainCutBetweenTwoFeedsIsJoinedIfItRunsOftenEnoughForTheShorterOne() {
        TestNetwork network = networkOfTwoFeeds();
        addTrip(network, "long:T1", List.of("x:A", "x:B"), 0);
        addTrip(network, "short:T2", List.of("x:B", "x:C"), 1000);
        network.built().addSeatTransfers(List.of(new SeatTransfers.Pair("long:T1", "short:T2", false)));

        assertThatOneTrainRunsThroughB(network, "long:T1+short:T2");
    }

    // A and R share the minute at X, as a diverted train can with one that has nothing to do with it
    @Test
    void anAlteredTrainIsRegularWhereItUsuallyCallsAndADivertedOneIsNot() {
        TestNetwork network = networkOfTwoFeeds();
        BitSet otherDays = new BitSet();
        otherDays.set(DAY_COUNT, 2 * DAY_COUNT + 8);
        BitSet allDays = new BitSet();
        allDays.set(0, 2 * DAY_COUNT + 8);
        network.addServices(Map.of("OTHER", ServiceDays.of(otherDays, FIRST_DAY),
                "ALL", ServiceDays.of(allDays, FIRST_DAY)));
        addTrip(network, "long:R", List.of("x:A", "x:B"), new TripInfo("1", null, null), "ALL", 0);
        addTrip(network, "long:USUAL", List.of("x:B", "x:C"), new TripInfo("2", null, null), "OTHER", 0);
        addTrip(network, "long:DIVERTED", List.of("x:A", "x:C"), new TripInfo("2", null, null), "S", 0);
        addTrip(network, "long:USUAL3", List.of("x:B", "x:C"), new TripInfo("3", null, null), "OTHER", 5000);
        addTrip(network, "long:MOVED", List.of("x:B", "x:C"), new TripInfo("3", null, null), "S", 9000);
        TimetableStore store = network.store(0);

        assertThat(IntStream.range(0, store.tripCount())
                .filter(trip -> !store.isRegularDeparture(store.firstEvent(trip))).mapToObj(store::tripId))
                .containsExactly("long:DIVERTED");
    }

    private static void assertThatOneTrainRunsThroughB(TestNetwork network, String tripId) {
        TimetableStore store = network.store(0);

        assertThat(store.tripCount()).isEqualTo(1);
        assertThat(store.tripId(0)).isEqualTo(tripId);
        assertThat(store.isRegularDeparture(1)).as("at B").isTrue();
    }

    private static TestNetwork networkOfTwoFeeds() {
        TestNetwork network = new TestNetwork();
        FeedValidity validity = new FeedValidity(LocalDate.ofEpochDay(FIRST_DAY), LocalDate.ofEpochDay(FIRST_DAY));
        network.built().addFeedTimespan(new FeedTimespan("long", validity, List.of(), List.of()), 8);
        network.built().addFeedTimespan(new FeedTimespan("short", validity, List.of(), List.of()), 4);
        BitSet days = new BitSet();
        days.set(0, DAY_COUNT);
        network.addServices(Map.of("S", ServiceDays.of(days, FIRST_DAY)));
        List<String> ids = List.of("x:A", "x:B", "x:C");
        for (int i = 0; i < ids.size(); i++) {
            network.addStationIfAbsent(Station.builder().id(ids.get(i)).name(ids.get(i))
                    .latitude(50.0 + i).longitude(10.0).build());
        }
        return network;
    }

    /** Leaves its first stop at firstSeconds and each next one 1000 s later, after a stop of 400 s. */
    private static void addTrip(TestNetwork network, String tripId, List<String> stops, int firstSeconds) {
        addTrip(network, tripId, stops, NO_INFO, "S", firstSeconds);
    }

    private static void addTrip(TestNetwork network, String tripId, List<String> stops, TripInfo info,
                                String serviceId, int firstSeconds) {
        network.addTrip(tripId, stops, info, serviceId, DataQuality.EXACT);
        for (int leg = 0; leg + 1 < stops.size(); leg++) {
            int departureSeconds = firstSeconds + 1000 * leg;
            network.addLeg(tripId, stops.get(leg), stops.get(leg + 1), departureSeconds, departureSeconds + 600);
        }
    }
}

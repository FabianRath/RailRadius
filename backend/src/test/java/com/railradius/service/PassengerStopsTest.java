package com.railradius.service;

import com.railradius.model.Connection;
import com.railradius.model.Station;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Where a feed's pickup_type and drop_off_type let passengers on and off, on gtfs-mini's nu feed. */
class PassengerStopsTest {

    private static final TripInfo NO_INFO = new TripInfo(null, null, null);

    @TempDir
    Path tempDir;

    @Test
    void trainRunsThroughAStopClosedToPassengersAndNoStationIsLeftThere() throws IOException {
        ServedGraph served = GtfsTestFixtures.load(tempDir, "nu").served();

        assertThat(calls(served.store(), "nu:NT1")).containsExactly("nu:NA -28800", "nu:NC 30000-30000",
                "nu:ND 32400-32700", "nu:NE 34200-");
        assertThat(served.station("nu:NB")).isNull();
    }

    @Test
    void tripWithOneStopLeftForPassengersIsDropped() throws IOException {
        ServedGraph served = GtfsTestFixtures.load(tempDir, "nu").served();

        assertThat(calls(served.store(), "nu:NT5")).isEmpty();
        assertThat(served.station("nu:NM")).isNull();
    }

    @Test
    void tripStartsWhereTheFirstPassengerMayBoardAndEndsWhereTheLastMayLeave() throws IOException {
        ServedGraph served = GtfsTestFixtures.load(tempDir, "nu").served();

        assertThat(calls(served.store(), "nu:NT6")).containsExactly("nu:NF -61800", "nu:NI 63600-");
        assertThat(served.stations().values()).extracting(Station::getId).containsExactlyInAnyOrder("nu:NA", "nu:NC",
                "nu:ND", "nu:NE", "nu:NF", "nu:NG", "nu:NH", "nu:NI");
    }

    @Test
    void trainThatStopsTwiceInARowAtAStationRunsOnFromIt() throws IOException {
        ServedGraph served = GtfsTestFixtures.load(tempDir, "nu").served();

        // NT7 calls at NH, passes NB, which is closed, and calls at NH again
        assertThat(calls(served.store(), "nu:NT7")).containsExactly("nu:NG -64800", "nu:NH 65400-65700",
                "nu:NI 66600-");
    }

    @Test
    void trainThatLetsPassengersOffAndThenOnAtAStationIsOpenThere() throws IOException {
        TimetableStore store = GtfsTestFixtures.load(tempDir, "nu").served().store();

        // NT7 at NH: its first call there is for leaving only, its second for boarding only
        int secondStop = store.firstEvent(GtfsTestFixtures.tripsOf(store, "nu:NT7").findFirst().orElseThrow()) + 1;
        assertThat(store.access().mayAlight(secondStop)).isTrue();
        assertThat(store.access().mayBoard(secondStop)).isTrue();
    }

    @Test
    void placeTrainsOnlyPassNeverStandsForAStation() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "nu");

        assertThat(TestNetwork.isPassengerStop(network, "nu:NB")).isFalse();
        assertThat(TestNetwork.isPassengerStop(network, "nu:NC")).isTrue();
    }

    @Test
    void stationWhereTheTrainOnlyLetsPassengersOnIsNotReachedButIsAStart() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "nu");

        assertThat(reached(graph, "nu:NA", 0)).containsExactlyInAnyOrder("nu:ND", "nu:NE");
        assertThat(reached(graph, "nu:NC", 0)).containsExactlyInAnyOrder("nu:ND", "nu:NE", "nu:NF");
    }

    @Test
    void noChangeIsMadeWhereTheTrainMayNotBeLeft() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "nu");

        // NT2 leaves NC 20 min after NT1 calls there
        assertThat(reached(graph, "nu:NA", 5)).doesNotContain("nu:NC", "nu:NF");
    }

    @Test
    void noTrainIsBoardedWhereItOnlyLetsPassengersOff() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "nu");

        // NT1 leaves ND 35 min after NT3 arrives there
        assertThat(reached(graph, "nu:NG", 5)).contains("nu:ND").doesNotContain("nu:NE");
        assertThat(reached(graph, "nu:ND", 5)).isEmpty();
        assertThat(graph.nextStationCount("nu:ND")).isZero();
    }

    @Test
    void stopByArrangementIsAStop() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "nu");

        assertThat(reached(graph, "nu:NG", 0)).contains("nu:NH", "nu:NI");
        assertThat(reached(graph, "nu:NH", 0)).containsExactly("nu:NI");
    }

    @Test
    void networkReachKeepsToTheSameStops() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "nu");
        NetworkReachSearch search = new NetworkReachSearch(graph);

        assertThat(stations(search.search("nu:NA", 5, paths -> { }), "nu:NA"))
                .containsExactlyInAnyOrder("nu:ND", "nu:NE");
        assertThat(stations(search.search("nu:NG", 5, paths -> { }), "nu:NG"))
                .containsExactlyInAnyOrder("nu:ND", "nu:NH", "nu:NI");
    }

    // Two trains alike but for their days and that T2 may not be left at B, or not boarded at A
    @Test
    void aTwinThatMayNotBeBoardedOrLeftAddsNoDays() {
        TimetableStore noLeaving = storeOfTwins(new byte[] {StopAccess.OPEN, StopAccess.NO_ALIGHTING, StopAccess.OPEN});
        TimetableStore noBoarding = storeOfTwins(new byte[] {StopAccess.NO_BOARDING, StopAccess.OPEN, StopAccess.OPEN});

        assertThat(noLeaving.tripCount()).isEqualTo(2);
        assertThat(noLeaving.rideDays(0, 1).epochDays()).containsExactly(100);
        assertThat(noLeaving.rideDays(0, 2).epochDays()).containsExactly(100, 101);
        assertThat(noBoarding.rideDays(0, 1).epochDays()).containsExactly(100);
    }

    private static TimetableStore storeOfTwins(byte[] accessOfSecond) {
        TestNetwork network = new TestNetwork();
        network.addServices(Map.of("x:S1", days(100), "x:S2", days(101)));
        addTrip(network, "x:T1", "x:S1", TestNetwork.ALL_OPEN);
        addTrip(network, "x:T2", "x:S2", accessOfSecond);
        return network.store(0);
    }

    private static void addTrip(TestNetwork network, String tripId, String serviceId, byte[] access) {
        List<String> stops = List.of("x:A", "x:B", "x:C");
        network.addTrip(tripId, stops, access, NO_INFO, serviceId, DataQuality.EXACT);
        IntStream.range(0, stops.size() - 1).forEach(leg -> network.addConnection(Connection.builder().tripId(tripId)
                .routeName("R").fromStopId(stops.get(leg)).toStopId(stops.get(leg + 1))
                .departureTimeSeconds(1000 * (leg + 1)).arrivalTimeSeconds(1000 * (leg + 1) + 600).build()));
    }

    private static ServiceDays days(int epochDay) {
        BitSet days = new BitSet();
        days.set(0);
        return ServiceDays.of(days, epochDay);
    }

    /** The trip's stops, each with its arrival and departure in seconds; none if the store has no such trip. */
    private static List<String> calls(TimetableStore store, String tripId) {
        return GtfsTestFixtures.tripsOf(store, tripId)
                .flatMap(trip -> IntStream.range(store.firstEvent(trip), store.endEvent(trip)))
                .mapToObj(event -> store.stations().id(store.station(event)) + " "
                        + time(store.arrivalSeconds(event)) + "-" + time(store.departureSeconds(event)))
                .toList();
    }

    private static String time(int seconds) {
        return seconds == TimetableStore.NO_LEG ? "" : String.valueOf(seconds);
    }

    private static Set<String> reached(TransitGraph graph, String start, int maxTransfers) {
        return stations(GtfsTestFixtures.liveResult(graph, start, maxTransfers), start);
    }

    private static Set<String> stations(CompactResult result, String start) {
        return GtfsTestFixtures.journeys(result).keySet().stream().filter(id -> !id.equals(start))
                .collect(Collectors.toSet());
    }
}

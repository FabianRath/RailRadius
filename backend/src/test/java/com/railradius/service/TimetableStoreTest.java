package com.railradius.service;

import com.railradius.dto.RunningDays;
import com.railradius.model.Connection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class TimetableStoreTest {

    private static final TripInfo NO_INFO = new TripInfo(null, null, null);
    private static final int HOUR_SECONDS = 3600;

    @Test
    void tripsWithTheSameStationsAndTimesBecomeOneThatRunsOnAllTheirDays() {
        RailNetwork network = new RailNetwork();
        network.addServices(Map.of("x:S1", days(100), "x:S2", days(101), "x:S3", days(102)));
        addTrip(network, "x:T2", "x:S2", 0);
        addTrip(network, "x:T1", "x:S1", 0);
        addTrip(network, "x:T3", "x:S3", HOUR_SECONDS);

        TimetableStore store = TimetableStore.build(network, 0);

        assertThat(store.tripCount()).isEqualTo(2);
        assertThat(store.tripId(0)).isEqualTo("x:T1");
        assertThat(store.dayPatterns().days(store.dayPattern(0)).epochDays()).containsExactly(100, 101);
        assertThat(store.tripId(1)).isEqualTo("x:T3");
        assertThat(IntStream.range(0, store.stations().size()).mapToObj(store.stations()::id))
                .containsExactly("x:A", "x:B", "x:C");
    }

    @Test
    void aTrainIsNamedAfterTheTripOfItsFeedWithTheMostDaysLeft() {
        RailNetwork network = new RailNetwork();
        network.addServices(Map.of("x:PAST", days(97, 98, 99, 100), "x:S1", days(101), "x:S2", days(102, 103),
                "y:S3", days(104, 105, 106)));
        addTrip(network, "x:T0", "x:PAST", 0);
        addTrip(network, "x:T1", "x:S1", 0);
        addTrip(network, "x:T2", "x:S2", 0);
        // Another feed's copy of the train does not take over, however long it runs
        addTrip(network, "y:T3", "y:S3", 0);

        TimetableStore store = TimetableStore.build(network, 101);

        assertThat(store.tripCount()).isEqualTo(1);
        assertThat(store.tripId(0)).isEqualTo("x:T2");
    }

    @Test
    void aTrainOfSeveralLinesHasThemAllWithoutCodesAndTwins() {
        assertThat(TimetableStoreBuilder.lineOf(List.of("S2", "REX7"))).isEqualTo("S2 / REX7");
        assertThat(TimetableStoreBuilder.lineOf(List.of("S 2", "S2"))).isEqualTo("S 2");
        assertThat(TimetableStoreBuilder.lineOf(List.of("RE", "RE11"))).isEqualTo("RE11");
        assertThat(TimetableStoreBuilder.lineOf(List.of("91N", "NJ"))).isEqualTo("NJ");
        assertThat(TimetableStoreBuilder.lineOf(List.of("90", "88"))).isEqualTo("90");
        assertThat(TimetableStoreBuilder.lineOf(List.of("S4", "S41"))).isEqualTo("S4 / S41");
        assertThat(TimetableStoreBuilder.lineOf(List.of("S10", "Os 5015"))).isEqualTo("S10");
        assertThat(TimetableStoreBuilder.lineOf(List.of("367 HARGITA", "IR 367"))).isEqualTo("367 HARGITA");
    }

    // #257: theta's trip IDs sort after testamerica's, but theta lies in Europe like alpha
    @Test
    void eachRegionsTripsEventsAndStationsAreContiguous(@TempDir Path dir) throws IOException {
        RailNetwork network = GtfsTestFixtures.networkWithWorldBorders(dir, "alpha", "testamerica", "theta");
        TimetableStore store = TimetableStore.build(network, 0);
        IntFunction<String> stationRegion = station -> network.getStation(store.stations().id(station)).getRegion();

        assertThat(runs(IntStream.range(0, store.tripCount())
                .mapToObj(trip -> stationRegion.apply(store.station(store.firstEvent(trip))))))
                .containsExactly("europe", "north-america");
        assertThat(runs(IntStream.range(0, store.eventCount()).mapToObj(event ->
                stationRegion.apply(store.station(event))))).containsExactly("europe", "north-america");
        assertThat(runs(IntStream.range(0, store.stations().size()).mapToObj(stationRegion)))
                .containsExactly("europe", "north-america");
    }

    /** The values with each run of equal ones once: a value twice means its run was broken. */
    private static List<String> runs(Stream<String> values) {
        List<String> runs = new ArrayList<>();
        values.forEach(value -> {
            if (runs.isEmpty() || !runs.getLast().equals(value)) runs.add(value);
        });
        return runs;
    }

    @Test
    void departuresAtAStationAreSortedByTimeThenEvent(@TempDir Path dir) throws IOException {
        TimetableStore store = TimetableStore.build(GtfsTestFixtures.network(dir, "zeta"), 0);
        int station = store.stations().indexOf("zeta:Z2").orElseThrow();

        List<Long> departures = IntStream.range(store.departuresStart(station), store.departuresEnd(station))
                .mapToObj(position -> (long) store.departureSeconds(store.departureEventAt(position)) << Integer.SIZE
                        | store.departureEventAt(position))
                .toList();

        assertThat(departures).hasSizeGreaterThan(1).isSorted();
    }

    @Test
    void eachStationCountsTheStationsItsTripsRunToNext() {
        RailNetwork network = new RailNetwork();
        addTrip(network, "x:T1", null, 0);
        addTrip(network, "x:T2", null, HOUR_SECONDS);
        network.addTrip("x:T3", List.of("x:A", "x:C"), NO_INFO, null, DataQuality.EXACT);
        network.addConnection(connection("x:T3", "x:A", "x:C", 100, 400));

        TimetableStore store = TimetableStore.build(network, 0);

        assertThat(IntStream.range(0, store.stations().size()).map(store::nextStationCount)).containsExactly(2, 1, 0);
    }

    @Test
    void eachStationCountsTheTripsThatStopThereOnceEvenIfTheyStopTwice() {
        RailNetwork network = new RailNetwork();
        addTrip(network, "x:T1", null, 0);
        network.addTrip("x:T2", List.of("x:A", "x:B", "x:A"), NO_INFO, null, DataQuality.EXACT);
        network.addConnection(connection("x:T2", "x:A", "x:B", 1000, 1100));
        network.addConnection(connection("x:T2", "x:B", "x:A", 1200, 1300));

        TimetableStore store = TimetableStore.build(network, 0);

        assertThat(IntStream.range(0, store.stations().size())
                .map(station -> store.stoppingTripCount(station, NetworkMode.LIVE)))
                .containsExactly(2, 2, 1);
    }

    @Test
    void aStationCountsTheTripsOfEveryStopMergedIntoIt(@TempDir Path dir) throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(dir, "alpha", "beta");

        assertThat(graph.stoppingTripCount("beta:B1", NetworkMode.LIVE)).isEqualTo(5);
        assertThat(graph.stoppingTripCount("alpha:A1", NetworkMode.LIVE)).isEqualTo(1);
        assertThat(graph.stoppingTripCount("x:unknown", NetworkMode.LIVE)).isZero();
    }

    @Test
    void stationTableFindsEachStationByItsIdAndNoOther() {
        StationTable table = StationTable.of(List.of("x:A", "x:Bé", "y:A"));

        assertThat(IntStream.range(0, table.size()).mapToObj(table::id)).containsExactly("x:A", "x:Bé", "y:A");
        assertThat(table.indexOf("x:Bé")).hasValue(1);
        assertThat(table.indexOf("y:A")).hasValue(2);
        assertThat(table.indexOf("x:B")).isEmpty();
    }

    @Test
    void aTripWithoutCalendarKeepsEveryDayApartFromAServiceThatNeverRuns() {
        DayPatterns.Builder builder = new DayPatterns.Builder();
        int everyDay = builder.intern(ServiceDays.EVERY_DAY);
        int never = builder.intern(days());
        int someDay = builder.intern(days(100));

        DayPatterns patterns = builder.build();

        assertThat(builder.intern(days(100))).isEqualTo(someDay);
        assertThat(never).isNotEqualTo(everyDay);
        assertThat(patterns.days(everyDay)).isSameAs(ServiceDays.EVERY_DAY);
    }

    @Test
    void rideDaysCountTheTwinTripsThatArriveAtTheSameTime(@TempDir Path dir) throws IOException {
        TimetableStore store = TimetableStore.build(GtfsTestFixtures.network(dir, "zeta"), 0);
        int trip = IntStream.range(0, store.tripCount()).filter(t -> store.tripId(t).equals("zeta:ZT10"))
                .findFirst().orElseThrow();
        int alight = IntStream.range(store.firstEvent(trip), store.endEvent(trip))
                .filter(event -> store.stations().id(store.station(event)).equals("zeta:Z9")).findFirst().orElseThrow();

        ServiceDays days = store.rideDays(store.firstEvent(trip), alight);

        assertThat(JourneyRunningDays.describe(days, 0)).get().extracting(RunningDays::getWeekdays)
                .isEqualTo(List.of(1, 2, 3, 4, 5, 6, 7));
    }

    private static void addTrip(RailNetwork network, String tripId, String serviceId, int laterSeconds) {
        network.addTrip(tripId, List.of("x:A", "x:B", "x:C"), NO_INFO, serviceId, DataQuality.EXACT);
        network.addConnection(connection(tripId, "x:A", "x:B", 100 + laterSeconds, 200 + laterSeconds));
        network.addConnection(connection(tripId, "x:B", "x:C", 300 + laterSeconds, 400 + laterSeconds));
    }

    private static Connection connection(String tripId, String fromId, String toId, int departureSeconds,
                                         int arrivalSeconds) {
        return Connection.builder().tripId(tripId).routeName("R").fromStopId(fromId).toStopId(toId)
                .departureTimeSeconds(departureSeconds).arrivalTimeSeconds(arrivalSeconds).build();
    }

    private static ServiceDays days(int... epochDays) {
        BitSet bits = new BitSet();
        for (int day : epochDays) bits.set(day);
        return ServiceDays.of(bits, 0);
    }
}

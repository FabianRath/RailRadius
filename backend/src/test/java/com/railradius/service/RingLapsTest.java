package com.railradius.service;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Ring lines whose feed ends each lap at one station and starts the next one there (#397), on gtfs-mini's testring:
 * eight stations on a circle, 5 minutes apart, cut at R1, and two lines that end where they start but are no rings.
 */
class RingLapsTest {

    private static final String LAP = "R1 R2 R3 R4 R5 R6 R7 R8 R1";
    private static final String LAP_AND_HALF = LAP + " R2 R3 R4 R5";

    @TempDir
    static Path tempDir;

    // No test changes it
    private static TransitGraph graph;

    @BeforeAll
    static void load() throws IOException {
        graph = GtfsTestFixtures.load(tempDir, "testring");
    }

    @Test
    void aLapGoesOnWithTheNextOneUpToHalfWayRound() {
        assertThat(stops("testring:K1+testring:K2")).containsExactly(LAP_AND_HALF);
        assertThat(lastArrivalSeconds("testring:K1+testring:K2")).isEqualTo(9 * 3600);
        assertThat(tripIds()).contains("testring:A1+testring:A2");
    }

    // The other way round it is 25 minutes
    @Test
    void aRideOverTheCutGoesTheShortWayWithoutAChange() {
        CompactResult result = GtfsTestFixtures.liveResult(graph, "testring:R7", 0);

        GtfsTestFixtures.JourneyValue journey = GtfsTestFixtures.journeys(result).get("testring:R2");
        assertThat(journey.durationMinutes()).isEqualTo(15);
        assertThat(CompactResult.stationIds(result.served().lines(), journey.startId(), journey.rides()))
                .containsExactly("testring:R7", "testring:R8", "testring:R1", "testring:R2");
    }

    // Who boards after the cut boards the next lap, which has the ride already
    @Test
    void nobodyBoardsWhereALapGoesOnIntoTheNext() {
        TimetableStore store = graph.served().store();
        int first = store.firstEvent(tripsOf("testring:K1+testring:K2").findFirst().orElseThrow());
        int cut = first + 8;

        assertThat(IntStream.range(first, cut)).allMatch(store.access()::mayBoard);
        assertThat(IntStream.range(cut, cut + 4)).noneMatch(store.access()::mayBoard);
        assertThat(IntStream.range(first + 1, cut + 5)).allMatch(store.access()::mayAlight);
    }

    @Test
    void theDaysTheNextLapDoesNotRunStayAsTheyWere() {
        assertThat(weekdays("testring:K3+testring:K4")).containsExactlyInAnyOrder(DayOfWeek.MONDAY,
                DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY);
        assertThat(weekdays("testring:K3")).containsExactlyInAnyOrder(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);
        assertThat(stops("testring:K3")).containsExactly(LAP);
        // Every day of the next lap is taken
        assertThat(tripIds()).doesNotContain("testring:K1", "testring:K2");
        assertThat(stops("testring:K4")).containsExactly(LAP);
    }

    @Test
    void aRideWithinALapKeepsAllItsDays() {
        TimetableStore store = graph.served().store();
        int first = store.firstEvent(tripsOf("testring:K3").findFirst().orElseThrow());

        ServiceDays days = store.rideDays(first + 2, first + 3, NetworkMode.LIVE);

        assertThat(days.epochDays().mapToObj(day -> LocalDate.ofEpochDay(day).getDayOfWeek()).distinct())
                .hasSize(7);
    }

    @Test
    void aLapBeforeMidnightGoesOnAfterIt() {
        assertThat(stops("testring:N1+testring:N2")).containsExactly(LAP_AND_HALF);
        assertThat(lastArrivalSeconds("testring:N1+testring:N2")).isEqualTo(24 * 3600 + 40 * 60);
    }

    // V1 meets only a lap the other way round, and L2 leaves 15 minutes after L1 arrives
    @Test
    void aTrainThatTurnsRoundOrWaitsDoesNotGoOn() {
        assertThat(List.of("testring:V1", "testring:W1", "testring:L1", "testring:L2"))
                .allSatisfy(tripId -> assertThat(stops(tripId)).hasSize(1))
                .noneMatch(tripId -> tripIds().stream().anyMatch(id -> id.startsWith(tripId + "+")));
    }

    // G1 arrives a minute before G2, and only H leaves after them
    @Test
    void aNextLapIsOnlyOneTrains() {
        assertThat(weekdays("testring:G1+testring:H")).containsExactlyInAnyOrder(DayOfWeek.MONDAY,
                DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY);
        assertThat(weekdays("testring:G2+testring:H")).containsExactlyInAnyOrder(DayOfWeek.SATURDAY,
                DayOfWeek.SUNDAY);
        assertThat(weekdays("testring:G2")).hasSize(5);
    }

    @Test
    void linesThatEndWhereTheyStartButAreNoRingsStayAsTheyAre() {
        assertThat(List.of("testring:O1", "testring:O2")).allSatisfy(
                tripId -> assertThat(stops(tripId)).containsExactly("S1 S2 S3 S2 S1"));
        assertThat(List.of("testring:F1", "testring:F2")).allSatisfy(
                tripId -> assertThat(stops(tripId)).containsExactly("F1 F3 F2 F1"));
        assertThat(tripIds()).noneMatch(id -> id.startsWith("testring:O1+") || id.startsWith("testring:F1+"));
    }

    @Test
    void aRideOverTheCutNamesTheLapBoarded() {
        assertThat(GtfsTestFixtures.tripInfo(graph.served(), "testring:K1+testring:K2"))
                .contains(new TripInfo("4101", "Clockwise K1", "Ring Rail"));
        // Without a direction of its own a lap shows where it ends, and so does its copy of the next one
        assertThat(GtfsTestFixtures.tripInfo(graph.served(), "testring:A1+testring:A2"))
                .contains(new TripInfo("4201", "Ring R1", "Ring Rail"));
    }

    @Test
    void theCopiedStopsAreNoTrainsOfTheirOwn() {
        DailyTrains trains = DailyTrains.of(graph.served().store(), graph.served().feeds(), graph.todayEpochDay());

        // Every lap runs both stretches, but only copies run the first again
        assertThat(trainsBetween(trains, "R1", "R2")).isCloseTo(trainsBetween(trains, "R6", "R7"), within(1e-9));
    }

    private double trainsBetween(DailyTrains trains, String from, String to) {
        StationTable stations = graph.served().store().stations();
        return trains.between().get(DailyTrains.IndexPair.of(stations.indexOf("testring:" + from).orElseThrow(),
                stations.indexOf("testring:" + to).orElseThrow()));
    }

    private Set<String> tripIds() {
        TimetableStore store = graph.served().store();
        return IntStream.range(0, store.tripCount()).mapToObj(store::tripId).collect(Collectors.toSet());
    }

    private IntStream tripsOf(String tripId) {
        return GtfsTestFixtures.tripsOf(graph.served().store(), tripId);
    }

    /** "R1 R2 R3" for each store trip with this ID. */
    private List<String> stops(String tripId) {
        TimetableStore store = graph.served().store();
        return tripsOf(tripId).mapToObj(trip -> IntStream.range(store.firstEvent(trip), store.endEvent(trip))
                .mapToObj(event -> store.stations().id(store.station(event)).substring("testring:".length()))
                .collect(Collectors.joining(" "))).toList();
    }

    private int lastArrivalSeconds(String tripId) {
        TimetableStore store = graph.served().store();
        return store.arrivalSeconds(store.endEvent(tripsOf(tripId).findFirst().orElseThrow()) - 1);
    }

    private Set<DayOfWeek> weekdays(String tripId) {
        TimetableStore store = graph.served().store();
        return tripsOf(tripId).boxed().flatMap(trip -> store.dayPatterns().days(store.dayPattern(trip)).epochDays()
                .mapToObj(day -> LocalDate.ofEpochDay(day).getDayOfWeek())).collect(Collectors.toSet());
    }
}

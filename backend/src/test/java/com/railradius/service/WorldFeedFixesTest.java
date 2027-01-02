package com.railradius.service;

import com.railradius.dto.JourneyLeg;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/** The per-feed fixes the feeds outside Europe need (#244), on gtfs-mini's testthai and testchina feeds. */
class WorldFeedFixesTest {

    @TempDir
    Path tempDir;

    @Test
    void commuterLineFiledAsTramIsLoadedAsRailWhileTheRealTramStaysOut() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testthai");

        assertThat(network.getStation("testthai:TN")).isNotNull();
        assertThat(TestNetwork.neighbors(network, "testthai:TB")).contains("testthai:TN");
        assertThat(network.getStation("testthai:TS")).isNull();
    }

    @Test
    void tripGivenByHeadwaysRunsOnceForEachDepartureOfItsWindows() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testthai");

        // Bangkok's 06:00 is the reference clock's 00:00 (#242), so the runs leave 0, 20, 40, 60 and 90 min after it
        List<TestNetwork.Leg> headways = TestNetwork.legs(network, "testthai:TB", "testthai:TN").stream()
                .filter(connection -> connection.tripId().startsWith("testthai:TT2"))
                .toList();
        assertThat(headways)
                .extracting(connection -> connection.departureSeconds() / 60)
                .containsExactlyInAnyOrder(0, 20, 40, 60, 90);
        assertThat(headways)
                .allSatisfy(connection -> assertThat(connection.arrivalSeconds()
                        - connection.departureSeconds()).isEqualTo(30 * 60));
    }

    @Test
    void untimedStopTakesATimeBetweenTheTimedStopsAroundItAndAnUntimedLastStopIsDropped() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testthai");

        // TT7 leaves Bangkok at 16:00 (600 min on the reference clock) and reaches Ayutthaya at 17:30; Rangsit, with
        // blank times, lies 29 of the 70 km between them. Siam, untimed after the last timed stop, is left out
        assertThat(minutesOf(network, "testthai:TT7", "testthai:TB", "testthai:TN"))
                .containsExactly(tuple(10 * 60, 638));
        assertThat(TestNetwork.legs(network, "testthai:TN", "testthai:TA"))
                .extracting(connection -> connection.departureSeconds() / 60,
                        connection -> connection.arrivalSeconds() / 60)
                .containsExactly(tuple(638, 690));
        assertThat(network.getStation("testthai:TS")).isNull();
    }

    @Test
    void namesInTwoLanguagesShowTheEnglishOneWithoutTheOperatorPrefix() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "testthai");

        assertThat(graph.getStation("testthai:TB").getName()).isEqualTo("Bangkok");
        assertThat(graph.getStation("testthai:TN").getName()).isEqualTo("Rangsit");
        assertThat(GtfsTestFixtures.found(graph, "กรุงเทพ")).containsExactly("testthai:TB");
        TripInfo info = GtfsTestFixtures.tripInfo(graph.served(), "testthai:TT1").orElseThrow();
        assertThat(info.operator()).isEqualTo("Thai Rail");
        assertThat(info.headsign()).isEqualTo("Ayutthaya");
    }

    @Test
    void tripWithPlaceholderTimesFasterThanAnyTrainIsDropped() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testthai");

        assertThat(TestNetwork.tripIds(network)).contains("testthai:TT1").doesNotContain("testthai:TT4");
        assertThat(network.getStation("testthai:TC")).isNull();
    }

    @Test
    void tripListedAsPlaceholderIsDroppedThoughNoSpeedRuleFindsIt() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testthai");

        assertThat(TestNetwork.tripIds(network)).contains("testthai:TT1").doesNotContain("testthai:TT5");
    }

    @Test
    void agencyListedAsPlaceholderLosesAllItsTrips() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testthai");

        assertThat(TestNetwork.tripIds(network)).doesNotContain("testthai:TT6");
        assertThat(network.getStation("testthai:TG")).isNull();
    }

    @Test
    void arrivalADayTooLateAtAStopOverMidnightLosesTheDay() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testchina");

        // CT1 arrives at 23:50 of the first day, which the feed gives as 47:50, and leaves at 24:09
        assertThat(minutesOf(network, "testchina:CT1", "testchina:CA", "testchina:CB"))
                .containsExactly(tuple(22 * 60, 23 * 60 + 50));
        assertThat(minutesOf(network, "testchina:CT1", "testchina:CB", "testchina:CC"))
                .containsExactly(tuple(24 * 60 + 9, 25 * 60));
    }

    @Test
    void arrivalBeforeTimesThatRestartAfterMidnightKeepsItsDay() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testchina");

        // CT2 also leaves by its times before it arrives, but a day earlier it would arrive before it left Start
        assertThat(minutesOf(network, "testchina:CT2", "testchina:CA", "testchina:CB"))
                .containsExactly(tuple(24 * 60 + 40, 24 * 60 + 54));
    }

    @Test
    void stopOnAWrongClockGetsItsHourBackAndTheStopsAfterItLoseTheDay() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testclock");

        assertThat(minutesOf(network, "testclock:WT1", "testclock:WA", "testclock:WB"))
                .containsExactly(tuple(8 * 60 + 30, 9 * 60 + 20));
        assertThat(minutesOf(network, "testclock:WT1", "testclock:WB", "testclock:WC"))
                .containsExactly(tuple(9 * 60 + 25, 9 * 60 + 50));
        assertThat(minutesOf(network, "testclock:WT2", "testclock:WC", "testclock:WB"))
                .containsExactly(tuple(12 * 60, 12 * 60 + 20));
        assertThat(network.getStation("testclock:WB").getTimeZone()).isEqualTo("Europe/Berlin");
    }

    @Test
    void hopOfMoreThanADayThatNoTrainCoversInADayLessKeepsItsDay() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testclock");

        assertThat(minutesOf(network, "testclock:WT3", "testclock:WA", "testclock:WD"))
                .containsExactly(tuple(10 * 60, 35 * 60));
    }

    // By Berlin's clock KT1 leaves the evening before all year, KT2 only in winter and on 25 October, whose night is
    // an hour longer: both trips have a part that moves by 17 h, on other days
    @Test
    void aJourneysTimesAreThoseOfTheStationsClocks() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, LocalDate.of(2026, 10, 10), "testkorea");
        CompactResult result = GtfsTestFixtures.liveResult(graph, "testkorea:KA", 0);

        assertThat(new JourneyLegBuilder().toReachableStation(result, "testkorea:KC").orElseThrow().getLegs())
                .extracting(JourneyLeg::getDepartureTime, JourneyLeg::getArrivalTime)
                .containsExactly(tuple("11:00:00", "11:05:00"));
    }

    @Test
    void twoTrainsOfOneServiceKeepTheirOwnDaysWhereTheClocksChange() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testkorea");

        assertThat(firstAndLastDay(network, "testkorea:KT1@61200")).containsExactly("2026-10-09", "2026-10-24");
        assertThat(firstAndLastDay(network, "testkorea:KT1@57600")).containsExactly("2026-10-25", "2026-11-09");
        assertThat(firstAndLastDay(network, "testkorea:KT2@-25200")).containsExactly("2026-10-10", "2026-10-24");
        assertThat(firstAndLastDay(network, "testkorea:KT2@61200")).containsExactly("2026-10-24", "2026-10-24");
        assertThat(firstAndLastDay(network, "testkorea:KT2@57600")).containsExactly("2026-10-25", "2026-11-09");
    }

    @Test
    void anInSeatTransferHoldsForTheTripsAClockChangeSplit() throws IOException {
        TimetableStore store = GtfsTestFixtures.load(tempDir, "testkorea").served().store();

        assertThat(IntStream.range(0, store.tripCount()).mapToObj(store::tripId))
                .contains("testkorea:KT1@57600+testkorea:KT5@57600", "testkorea:KT1@61200+testkorea:KT5@61200")
                .noneMatch(tripId -> tripId.startsWith("testkorea:KT5"));
    }

    @Test
    void aStopTheFeedDoesNotKnowIsPassed() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testkorea");

        // 12:00 to 13:30 in Seoul is 04:00 to 05:30 in Berlin in winter, an hour later in summer
        assertThat(minutesOf(network, "testkorea:KT6@-28800", "testkorea:KA", "testkorea:KB"))
                .containsExactly(tuple(4 * 60, 5 * 60 + 30));
    }

    @Test
    void trainOfAFewDaysFasterThanAnyWhereOthersAreNotHasAWrongTimeAndIsDropped() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testkorea");

        assertThat(TestNetwork.tripIds(network)).noneMatch(tripId -> tripId.startsWith("testkorea:KT3"))
                .anyMatch(tripId -> tripId.startsWith("testkorea:KT4"))
                .anyMatch(tripId -> tripId.startsWith("testkorea:KT7"))
                .anyMatch(tripId -> tripId.startsWith("testkorea:KT8"));
    }

    private static List<String> firstAndLastDay(RailNetwork network, String tripId) {
        ServiceDays days = TestNetwork.serviceDays(network, tripId);
        return IntStream.of(days.epochDays().findFirst().orElseThrow(), days.lastEpochDay())
                .mapToObj(day -> LocalDate.ofEpochDay(day).toString()).toList();
    }

    @Test
    void wrongEnglishNameIsCorrectedByHandAndForgotten() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "testchina");

        assertThat(graph.getStation("testchina:CB").getName()).isEqualTo("Xuzhoudong");
        assertThat(GtfsTestFixtures.found(graph, "徐州东")).containsExactly("testchina:CB");
    }

    /** Departure and arrival of the trip's connections between the two stations, in minutes since midnight. */
    private static List<Tuple> minutesOf(RailNetwork network, String tripId, String fromStopId, String toStopId) {
        return TestNetwork.legs(network, fromStopId, toStopId).stream()
                .filter(connection -> connection.tripId().equals(tripId))
                .map(connection -> tuple(connection.departureSeconds() / 60,
                        connection.arrivalSeconds() / 60))
                .toList();
    }
}

package com.railradius.service;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Trains that a feed ends in the middle of their line and lets go on as another trip (#396), on testplaces and the
 * tests' {@code through-places.txt}: by block at Places Central, by line at Places Lines.
 */
class ThroughPlacesTest {

    @TempDir
    static Path tempDir;

    // No test changes it
    private static TransitGraph graph;

    @BeforeAll
    static void load() throws IOException {
        graph = GtfsTestFixtures.load(tempDir, "testplaces");
    }

    @Test
    void theNextTripOfTheBlockAtAListedPlaceIsTheSameTrain() {
        assertThat(tripIds()).contains("testplaces:1+testplaces:2").doesNotContain("testplaces:1", "testplaces:2");
        CompactResult direct = GtfsTestFixtures.liveResult(graph, "testplaces:PA", 0);

        assertThat(GtfsTestFixtures.journeys(direct)).containsKey("testplaces:PE");
    }

    // PG is near PA, where the train of 5 began: as Sydney's T9, whose far stations are nearer changed to
    @Test
    void aTrainThatComesBackNearItsStartIsDirectOnlyAsFarAsItLeadsOn() {
        assertThat(trips("testplaces:5>testplaces:6"))
                .containsExactly("Places A > Places B > Places Central > Places F");
        assertThat(trips("testplaces:6")).containsExactly("Places Central > Places F > Places G");
        assertThat(tripIds()).doesNotContain("testplaces:5", "testplaces:5+testplaces:6");
        assertThat(GtfsTestFixtures.journeys(GtfsTestFixtures.liveResult(graph, "testplaces:PA", 0)))
                .containsKey("testplaces:PF").doesNotContainKey("testplaces:PG");
    }

    // As Sydney's City Circle, round the city and through Central again
    @Test
    void aTrainIsDirectUpToTheStationItCallsAtAgain() {
        assertThat(trips("testplaces:17>testplaces:18"))
                .containsExactly("Places A > Places B > Places Central > Places D > Places F");
        assertThat(trips("testplaces:18"))
                .containsExactly("Places Central > Places D > Places F > Places Central > Places E");
    }

    // Who is there boards the trip itself, so no ride is offered twice
    @Test
    void nobodyBoardsTheCopyWhereTheTripItselfLeaves() {
        TimetableStore store = graph.served().store();
        int copy = GtfsTestFixtures.tripsOf(store, "testplaces:5>testplaces:6").findFirst().orElseThrow();
        int cut = store.firstEvent(copy) + 2;

        assertThat(store.access().mayBoard(cut)).isFalse();
        assertThat(store.access().mayBoard(cut - 1)).isTrue();
    }

    // At Places D stop 1+2, 13, 14 and 18; the copy of 17 and 18 is the train of 18
    @Test
    void aCopyCountsNoTrainTwice() {
        ServedGraph served = graph.served();
        DailyTrains trains = DailyTrains.of(served.store(), served.feeds(), graph.todayEpochDay());

        assertThat(trains.atStation()[served.store().stations().indexOf("testplaces:PD").orElseThrow()])
                .isEqualTo(4);
    }

    @Test
    void aTrainThatGoesBackTheWayItCameIsNotJoined() {
        assertThat(tripIds()).contains("testplaces:3", "testplaces:4");
    }

    @Test
    void onlyTripsOfOneBlockAreOneTrain() {
        assertThat(tripIds()).contains("testplaces:9", "testplaces:10", "testplaces:11", "testplaces:12");
    }

    @Test
    void theNextTripOfTheBlockMustLeaveWithin10Minutes() {
        assertThat(tripIds()).contains("testplaces:7", "testplaces:8");
    }

    @Test
    void aBlockJoinsNothingAtAPlaceOrOfALineThatIsNotListed() {
        assertThat(tripIds()).contains("testplaces:13", "testplaces:14", "testplaces:15", "testplaces:16");
    }

    @Test
    void theNextTripOfTheLineAtAListedPlaceIsTheSameTrain() {
        assertThat(tripIds()).contains("testplaces:21+testplaces:22");
    }

    @Test
    void theNextTripOfTheLineMustLeaveWithin3Minutes() {
        assertThat(tripIds()).contains("testplaces:23", "testplaces:24");
    }

    @Test
    void aLineMayHaveItsOwnWait() {
        assertThat(tripIds()).contains("testplaces:34+testplaces:35", "testplaces:36", "testplaces:37");
    }

    // As the Glacier Express, which changes railways at Disentis
    @Test
    void aListedTrainGoesOnWhoeverRunsIt() {
        assertThat(tripIds()).contains("testplaces:38+testplaces:39");
    }

    @Test
    void aLineJoinsNothingWithAnotherLineOrOperatorOrBackTheWayItCame() {
        assertThat(tripIds()).contains("testplaces:25", "testplaces:26", "testplaces:27", "testplaces:28",
                "testplaces:29", "testplaces:30");
    }

    @Test
    void aTrainThatDividesGoesOnAsBothItsParts() {
        assertThat(tripIds()).contains("testplaces:31+testplaces:32", "testplaces:31+testplaces:33");
    }

    private Set<String> tripIds() {
        TimetableStore store = graph.served().store();
        return IntStream.range(0, store.tripCount()).mapToObj(store::tripId).collect(Collectors.toSet());
    }

    /** "A > B > C" for each store trip with this ID. */
    private List<String> trips(String tripId) {
        TimetableStore store = graph.served().store();
        return GtfsTestFixtures.tripsOf(store, tripId)
                .mapToObj(trip -> IntStream.range(store.firstEvent(trip), store.endEvent(trip))
                        .mapToObj(event -> graph.getStation(store.stations().id(store.station(event))).getName())
                        .collect(Collectors.joining(" > ")))
                .toList();
    }
}

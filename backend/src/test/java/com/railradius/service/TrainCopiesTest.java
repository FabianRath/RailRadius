package com.railradius.service;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** One train in two feeds with other times or stops, on copyde and copybe, each at home on its side of the border. */
class TrainCopiesTest {

    @TempDir
    static Path tempDir;

    // No test changes it
    private static TransitGraph graph;

    @BeforeAll
    static void load() throws IOException {
        graph = GtfsTestFixtures.load(tempDir, "copyde", "copybe");
    }

    @Test
    void eachStationHasTheTimesOfTheFeedAtHomeThereAndNoStopItsFeedDoesNotKnow() {
        assertThat(trains("10")).containsExactly("Copy Cologne 08:00 > Copy Aachen 09:00/09:02 > "
                + "Copy Liege 10:05/10:07 > Copy Brussels 11:06");
    }

    @Test
    void aStopThatTheFeedAtHomeOnlyLeavesOutStays() {
        assertThat(trains("110")).containsExactly("Copy Cologne 13:00 > Copy Duren 13:30/13:31 > "
                + "Copy Aachen 14:00/14:02 > Copy Liege 15:01");
    }

    @Test
    void aCopyThatGoesFurtherLengthensTheTrainOnItsDaysOnly() {
        assertThat(trains("20")).containsExactlyInAnyOrder(
                "Copy Cologne 12:00 > Copy Aachen 13:00/13:02 > Copy Liege 14:00",
                "Copy Cologne 12:00 > Copy Aachen 13:00/13:02 > Copy Liege 14:03/14:05 > "
                        + "Copy Brussels 15:00/15:04 > Copy Ostend 15:40");
        assertThat(weekdays("copyde:DT2")).hasSize(6).doesNotContain(DayOfWeek.SATURDAY);
        assertThat(weekdays("copybe:BT2=copyde:DT2")).containsExactly(DayOfWeek.SATURDAY);
    }

    @Test
    void aShortenedCopyWithTheSameTimesIsLeftOut() {
        assertThat(tripIds()).contains("copyde:DT3").doesNotContain("copybe:BT3");
    }

    @Test
    void trainsOfOneNumberAnHourApartStayTwo() {
        assertThat(tripIds()).contains("copyde:DT4", "copybe:BT4");
    }

    @Test
    void aTrainAndItsThroughCoachesAreOneTrain() {
        assertThat(trains("407")).containsExactly("Copy Wuppertal 05:30 > Copy Cologne 06:00/06:02 > "
                + "Copy Aachen 07:00/07:10 > Copy Liege 08:10/08:12 > Copy Brussels 09:00");
        int trip = tripsOf("copyde:DT5=copybe:BT5").findFirst().orElseThrow();
        assertThat(graph.served().tripInfo(trip)).contains(new TripInfo("EC 407", "Copy Brussels", "Copy Bahn"));
    }

    @Test
    void trainsCoupledOnTheWayStayTwo() {
        assertThat(tripIds()).contains("copyde:DT6", "copybe:BT6");
    }

    @Test
    void whereTheTimesOfTwoFeedsDoNotFitTogetherOneHasThemAll() {
        assertThat(trains("70")).containsExactly("Copy Cologne 21:05 > Copy Aachen 21:20/21:22 > "
                + "Copy Liege 21:40/21:42 > Copy Brussels 22:05");
    }

    @Test
    void aTripAbroadThatAnotherFeedHasAllOfIsLeftOutWhateverItsNumber() {
        assertThat(tripIds()).contains("copybe:BT9").doesNotContain("copyde:DT8", "copyde:DT9");
    }

    private static Set<String> tripIds() {
        TimetableStore store = graph.served().store();
        return IntStream.range(0, store.tripCount()).mapToObj(store::tripId).collect(Collectors.toSet());
    }

    private static IntStream tripsOf(String tripId) {
        return GtfsTestFixtures.tripsOf(graph.served().store(), tripId);
    }

    private static Set<DayOfWeek> weekdays(String tripId) {
        TimetableStore store = graph.served().store();
        return tripsOf(tripId).boxed().flatMap(trip -> store.dayPatterns().days(store.dayPattern(trip)).epochDays()
                .mapToObj(day -> LocalDate.ofEpochDay(day).getDayOfWeek())).collect(Collectors.toSet());
    }

    /** "A 08:00 > B 09:00/09:02 > C 10:00" for each store trip with this number, with or without a category. */
    private static List<String> trains(String number) {
        TimetableStore store = graph.served().store();
        return IntStream.range(0, store.tripCount())
                .filter(trip -> number.equals(
                        graph.served().tripInfo(trip).orElseThrow().trainNumber().replace("EC ", "")))
                .mapToObj(trip -> {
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

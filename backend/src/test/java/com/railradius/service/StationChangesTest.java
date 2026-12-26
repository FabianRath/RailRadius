package com.railradius.service;

import com.railradius.model.Connection;
import com.railradius.model.Station;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/** The served store has "main" with all trains, or main and its platforms; the new one the other way round. */
class StationChangesTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 1, 1);
    private static final double METERS_PER_DEGREE = 111_320;

    @Test
    void aPlatformThatGotItsOwnEntryIsReportedAsASplit() {
        StationChanges changes = StationChanges.between(oneStation("gb:main"), twoStations("gb:main", "es:tief"));

        assertThat(changes.split()).extracting(change -> change.station().getId() + " " + change.other().getId())
                .containsExactly("gb:main es:tief");
        assertThat(changes.joined()).isEmpty();
        assertThat(changes.renamed()).isZero();
    }

    @Test
    void twoEntriesThatBecameOneAreReportedAsJoined() {
        StationChanges changes = StationChanges.between(twoStations("gb:main", "es:tief"), oneStation("gb:main"));

        assertThat(changes.joined()).extracting(change -> change.station().getId() + " " + change.other().getId())
                .containsExactly("gb:main es:tief");
        assertThat(changes.split()).isEmpty();
    }

    @Test
    void aStationThatOnlyGotAnotherIdIsCountedNotListed() {
        StationChanges changes = StationChanges.between(oneStation("gb:main"), oneStation("fr:main"));

        assertThat(changes.split()).isEmpty();
        assertThat(changes.joined()).isEmpty();
        assertThat(changes.renamed()).isEqualTo(1);
        assertThat(changes.added()).isZero();
        assertThat(changes.gone()).isZero();
    }

    @Test
    void aSplitIsSeenThoughTheStationsIdChangedToo() {
        StationChanges changes = StationChanges.between(oneStation("gb:main"), twoStations("fr:main", "es:tief"));

        assertThat(changes.split()).extracting(change -> change.other().getId()).containsExactly("es:tief");
        assertThat(changes.renamed()).isEqualTo(1);
    }

    @Test
    void nearEntriesWithLikeNamesComeFirstIfTheyDidNotStandSideBySideBefore() {
        StationTrains two = twoStations("gb:main", "es:tief");

        assertThat(StationChanges.between(oneStation("gb:main"), two).alike())
                .extracting(StationChanges.Change::isNew).containsExactly(true);
        assertThat(StationChanges.between(two, two).alike())
                .extracting(StationChanges.Change::isNew).containsExactly(false);
    }

    @Test
    void aSplitShowsTheTrainsADayOfBothPlaces() {
        StationChanges changes = StationChanges.between(oneStation("gb:main"), twoStations("gb:main", "es:tief"));

        assertThat(changes.split()).extracting(StationChanges.Change::trainsPerDay,
                StationChanges.Change::otherTrainsPerDay).containsExactly(tuple(3.0, 2.0));
    }

    // The report shows the first of each list only: a split between two feeds is the likelier fault
    @Test
    void splitsOfTwoFeedsComeFirstAndTheBusiestBeforeTheOthers() {
        StationTrains before = halls(Map.of());
        StationTrains after = halls(Map.of("B", "es:B", "C", "es:C", "D", "gb:D2"));

        assertThat(StationChanges.between(before, after).split()).extracting(change -> change.other().getId())
                .containsExactly("es:C", "es:B", "gb:D2");
    }

    @Test
    void placesWithoutACounterpartAreCountedAsNewOrGone() {
        StationChanges changes = StationChanges.between(trains(Map.of("main", "gb:main", "tief", "gb:main"), 0),
                trains(Map.of("main", "es:a", "tief", "es:b"), 7200));

        assertThat(changes.added()).isEqualTo(2);
        assertThat(changes.gone()).isEqualTo(1);
    }

    @Test
    void entriesHalfAKilometreApartOrOfOneTrainsTwoStopsAreNotSideBySide() {
        TestNetwork network = new TestNetwork();
        for (Station station : List.of(stop("a:1", "Halle", 0), stop("a:2", "Halle Nord", 500),
                stop("a:3", "Werk", 9000), stop("a:4", "Werk Tor", 9150))) {
            network.addStationIfAbsent(station);
        }
        ride(network, "a:T1", 3600, "a:1", "a:3", "a:4");
        ride(network, "a:T2", 7200, "a:2", "a:3");

        assertThat(StationChanges.between(stations(network), stations(network)).alike()).isEmpty();
    }

    @Test
    void theReportStaysShortHoweverMuchChanged() {
        Station station = stop("a:1", "A", 0);
        List<StationChanges.Change> many =
                Collections.nCopies(500, new StationChanges.Change(station, 9, station, 5, true));

        assertThat(new StationChanges(many, many, many, 0, 0, 0).report()).hasSizeLessThanOrEqualTo(41)
                .contains("One station before, two now (500)");
    }

    private static StationTrains oneStation(String id) {
        return trains(Map.of("main", id, "tief", id));
    }

    private static StationTrains twoStations(String main, String tief) {
        return trains(Map.of("main", main, "tief", tief));
    }

    /**
     * Four places far apart, each a hall whose trains the given IDs move to a second entry 150 m away: A keeps one
     * entry, B loses 1 train of 3, C 2 of 5 and D 3 of 7.
     */
    private static StationTrains halls(Map<String, String> secondEntries) {
        TestNetwork network = new TestNetwork();
        network.addStationIfAbsent(stop("x:west", "West", -90_000));
        List<String> names = List.of("A", "B", "C", "D");
        for (int hall = 0; hall < names.size(); hall++) {
            String main = "gb:" + names.get(hall);
            String second = secondEntries.getOrDefault(names.get(hall), main);
            network.addStationIfAbsent(stop(main, names.get(hall), 10_000 * hall));
            network.addStationIfAbsent(stop(second, names.get(hall) + " tief", 10_000 * hall + 150));
            for (int train = 0; train < 2 * hall + 1; train++) {
                ride(network, "x:" + names.get(hall) + train, 3600 * (5 + hall) + 60 * train, "x:west",
                        train < hall ? second : main);
            }
        }
        return stations(network);
    }

    /** Three trains through the main hall and two through the tunnel, 150 m away, between two far places. */
    private static StationTrains trains(Map<String, String> ids) {
        return trains(ids, 0);
    }

    private static StationTrains trains(Map<String, String> ids, int laterSeconds) {
        TestNetwork network = new TestNetwork();
        network.addStationIfAbsent(stop("x:west", "West", -90_000));
        network.addStationIfAbsent(stop("x:east", "East", 90_000));
        network.addStationIfAbsent(stop(ids.get("main"), "Halle", 0));
        network.addStationIfAbsent(stop(ids.get("tief"), "Halle tief", 150));
        for (int train = 0; train < 5; train++) {
            String here = ids.get(train < 3 ? "main" : "tief");
            ride(network, "x:T" + train, 3600 * (6 + train) + 60 * train + laterSeconds, "x:west", here, "x:east");
        }
        return stations(network);
    }

    /** A trip through these stations, 1800 s from each departure to the next. */
    private static void ride(TestNetwork network, String tripId, int departureSeconds, String... stops) {
        network.addTrip(tripId, List.of(stops), new TripInfo(null, null, null), null, DataQuality.EXACT);
        for (int leg = 0; leg + 1 < stops.length; leg++) {
            network.addConnection(leg(tripId, stops[leg], stops[leg + 1], departureSeconds + 1800 * leg));
        }
    }

    private static StationTrains stations(TestNetwork network) {
        return new StoreFacts(network.built().servedData((int) TODAY.toEpochDay()), TODAY).stationTrains();
    }

    private static Connection leg(String tripId, String from, String to, int departureSeconds) {
        return Connection.builder().tripId(tripId).routeName("R").fromStopId(from).toStopId(to)
                .departureTimeSeconds(departureSeconds).arrivalTimeSeconds(departureSeconds + 1500).build();
    }

    private static Station stop(String id, String name, int metersNorth) {
        return Station.builder().id(id).name(name).latitude(50 + metersNorth / METERS_PER_DEGREE).longitude(8.0)
                .build();
    }
}

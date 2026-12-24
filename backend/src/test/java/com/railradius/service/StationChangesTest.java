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

    /** Three trains through the main hall and two through the tunnel, 150 m away, between two far places. */
    private static StationTrains trains(Map<String, String> ids) {
        RailNetwork network = new RailNetwork();
        network.addStationIfAbsent(stop("x:west", "West", -90_000));
        network.addStationIfAbsent(stop("x:east", "East", 90_000));
        network.addStationIfAbsent(stop(ids.get("main"), "Halle", 0));
        network.addStationIfAbsent(stop(ids.get("tief"), "Halle tief", 150));
        for (int train = 0; train < 5; train++) {
            String here = ids.get(train < 3 ? "main" : "tief");
            String tripId = "x:T" + train;
            int departure = 3600 * (6 + train) + 60 * train;
            network.addTrip(tripId, new ArrayList<>(List.of("x:west", here, "x:east")),
                    new TripInfo(null, null, null), null, DataQuality.EXACT);
            network.addConnection(leg(tripId, "x:west", here, departure));
            network.addConnection(leg(tripId, here, "x:east", departure + 1800));
        }
        return new StoreFacts(network.servedData((int) TODAY.toEpochDay()), TODAY).stationTrains();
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

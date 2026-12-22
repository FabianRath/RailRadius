package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/** The per-feed fixes the feeds outside Europe need (#244), on gtfs-mini's testthai feed. */
class WorldFeedFixesTest {

    @TempDir
    Path tempDir;

    @Test
    void commuterLineFiledAsTramIsLoadedAsRailWhileTheRealTramStaysOut() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testthai");

        assertThat(network.getStation("testthai:TN")).isNotNull();
        assertThat(network.getNeighbors("testthai:TB")).contains("testthai:TN");
        assertThat(network.getStation("testthai:TS")).isNull();
    }

    @Test
    void tripGivenByHeadwaysRunsOnceForEachDepartureOfItsWindows() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testthai");

        // Bangkok's 06:00 is the reference clock's 00:00 (#242), so the runs leave 0, 20, 40, 60 and 90 min after it
        assertThat(network.getConnections("testthai:TB", "testthai:TN"))
                .filteredOn(connection -> connection.getTripId().startsWith("testthai:TT2"))
                .extracting(connection -> connection.getDepartureTimeSeconds() / 60)
                .containsExactlyInAnyOrder(0, 20, 40, 60, 90);
        assertThat(network.getConnections("testthai:TB", "testthai:TN"))
                .filteredOn(connection -> connection.getTripId().startsWith("testthai:TT2"))
                .allSatisfy(connection -> assertThat(connection.getArrivalTimeSeconds()
                        - connection.getDepartureTimeSeconds()).isEqualTo(30 * 60));
    }

    @Test
    void untimedStopTakesATimeBetweenTheTimedStopsAroundItAndAnUntimedLastStopIsDropped() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testthai");

        // TT7 leaves Bangkok at 16:00 (600 min on the reference clock) and reaches Ayutthaya at 17:30; Rangsit, with
        // blank times, lies 29 of the 70 km between them. Siam, untimed after the last timed stop, is left out
        assertThat(network.getConnections("testthai:TB", "testthai:TN"))
                .filteredOn(connection -> connection.getTripId().equals("testthai:TT7"))
                .extracting(connection -> connection.getArrivalTimeSeconds() / 60)
                .containsExactly(638);
        assertThat(network.getConnections("testthai:TN", "testthai:TA"))
                .extracting(connection -> connection.getDepartureTimeSeconds() / 60,
                        connection -> connection.getArrivalTimeSeconds() / 60)
                .containsExactly(tuple(638, 690));
        assertThat(network.getStation("testthai:TS")).isNull();
    }

    @Test
    void namesInTwoLanguagesShowTheEnglishOneWithoutTheOperatorPrefix() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "testthai");

        assertThat(graph.getStation("testthai:TB").getName()).isEqualTo("Bangkok");
        assertThat(graph.getStation("testthai:TN").getName()).isEqualTo("Rangsit");
        assertThat(graph.served().translatedNamesOf("testthai:TB")).contains("กรุงเทพ");
        TimetableStore store = graph.served().store();
        int trip = IntStream.range(0, store.tripCount())
                .filter(t -> store.tripId(t).equals("testthai:TT1")).findFirst().orElseThrow();
        TripInfo info = graph.served().tripInfo(trip).orElseThrow();
        assertThat(info.operator()).isEqualTo("Thai Rail");
        assertThat(info.headsign()).isEqualTo("Ayutthaya");
    }

    @Test
    void tripWithPlaceholderTimesFasterThanAnyTrainIsDropped() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testthai");

        assertThat(network.tripIds()).contains("testthai:TT1").doesNotContain("testthai:TT4");
        assertThat(network.getStation("testthai:TC")).isNull();
    }

    @Test
    void tripListedAsPlaceholderIsDroppedThoughNoSpeedRuleFindsIt() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testthai");

        assertThat(network.tripIds()).contains("testthai:TT1").doesNotContain("testthai:TT5");
    }

    @Test
    void agencyListedAsPlaceholderLosesAllItsTrips() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testthai");

        assertThat(network.tripIds()).doesNotContain("testthai:TT6");
        assertThat(network.getStation("testthai:TG")).isNull();
    }
}

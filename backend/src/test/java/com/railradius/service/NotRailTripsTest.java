package com.railradius.service;

import com.railradius.dto.RemovedStation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

class NotRailTripsTest {

    @TempDir
    Path tempDir;

    @Test
    void busAgencyPublishedAsRailIsDroppedAndItsOwnStopReportedAsRemoved() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "germany");

        assertThat(network.getStation("germany:GB")).isNull();
        assertThat(network.getNeighbors("germany:GK")).doesNotContain("germany:GB");
        assertThat(network.removedStations())
                .extracting(RemovedStation::getStopId, RemovedStation::getRule, RemovedStation::getGroup)
                .contains(tuple("germany:GB", "germany;agency;Germany Bus", "Bus lines published as rail"));
    }

    @Test
    void replacementBusRouteOfATrainAgencyIsDroppedByItsName() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "germany");

        assertThat(network.getStation("germany:GE")).isNull();
        assertThat(network.getNeighbors("germany:GK")).doesNotContain("germany:GE").contains("germany:GH");
        assertThat(network.removedStations())
                .extracting(RemovedStation::getStopId, RemovedStation::getRule, RemovedStation::getGroup)
                .contains(tuple("germany:GE", "germany;route;SEV", "Replacement buses filed under a train type"));
    }

    @Test
    void replacementBusOnATrainRouteIsDroppedByTheVehicleTypeOfItsStops() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "germany");

        assertThat(network.getStation("germany:GV")).isNull();
        assertThat(network.getNeighbors("germany:GK")).doesNotContain("germany:GV").contains("germany:GH");
        assertThat(network.removedStations())
                .extracting(RemovedStation::getStopId, RemovedStation::getRule, RemovedStation::getGroup)
                .contains(tuple("germany:GV", "germany;stop-type;700", "Replacement buses that only their stops mark"));
        assertThat(network.removedStations()).extracting(RemovedStation::getStopId).doesNotContain("germany:GK");
    }

    @Test
    void tripCallingAtACoachStopIsDroppedButItsStationKeepsItsTrains() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "france");

        assertThat(network.getStation("france:StopArea:OCE87146100")).isNotNull();
        assertThat(network.getStation("france:StopArea:OCE87146999")).isNull();
        assertThat(network.getNeighbors("france:StopArea:OCE87146100"))
                .doesNotContain("france:StopArea:OCE87146999");
        assertThat(network.removedStations()).extracting(RemovedStation::getStopId, RemovedStation::getName)
                .containsExactly(tuple("france:StopArea:OCE87146999", "Coach Village"));
    }

    @Test
    void metroStopCutsTripsSoThroughTrainsKeepTheirRailPartsAndMetroTripsVanish() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testjapan");

        assertThat(network.getStation("testjapan:JM1")).isNull();
        assertThat(network.getStation("testjapan:JM2")).isNull();
        assertThat(network.getNeighbors("testjapan:JC")).containsExactly("testjapan:JA");
        assertThat(network.getNeighbors("testjapan:JA")).isEmpty();
        assertThat(network.getNeighbors("testjapan:JB")).containsExactly("testjapan:JD");
        assertThat(network.removedStations())
                .extracting(RemovedStation::getStopId, RemovedStation::getRule, RemovedStation::getGroup)
                .contains(
                        tuple("testjapan:JM1", "testjapan;stop;JM1", "Metro stations that through trains also call at"),
                        tuple("testjapan:JM2", "testjapan;stop;JM2", "Metro stations that through trains also call at"));
    }

    @Test
    void metroHopBetweenTwoRailStationsIsCutButTheRestOfTheTripStays() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testjapan");

        assertThat(network.getNeighbors("testjapan:JB")).containsExactly("testjapan:JD");
        assertThat(network.getNeighbors("testjapan:JD")).isEmpty();
        assertThat(network.getStation("testjapan:JE")).isNull();
        assertThat(network.removedStations()).extracting(RemovedStation::getStopId, RemovedStation::getRule)
                .contains(tuple("testjapan:JE", "testjapan;edge;JE|JD"));
    }
}

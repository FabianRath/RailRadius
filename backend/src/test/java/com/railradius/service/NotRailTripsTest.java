package com.railradius.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.railradius.dto.RemovedStation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

// Reads the log of FeedTripBuilder, which every class that loads feeds writes to
@Isolated
class NotRailTripsTest {

    @TempDir
    Path tempDir;

    @Test
    void busAgencyPublishedAsRailIsDroppedAndItsOwnStopReportedAsRemoved() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "germany");

        assertThat(network.getStation("germany:GB")).isNull();
        assertThat(TestNetwork.neighbors(network, "germany:GK")).doesNotContain("germany:GB");
        assertThat(network.removedStations())
                .extracting(RemovedStation::getStopId, RemovedStation::getRule, RemovedStation::getGroup)
                .contains(tuple("germany:GB", "germany;agency;Germany Bus", "Bus lines published as rail"));
    }

    @Test
    void replacementBusRouteOfATrainAgencyIsDroppedByItsName() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "germany");

        assertThat(network.getStation("germany:GE")).isNull();
        assertThat(TestNetwork.neighbors(network, "germany:GK")).doesNotContain("germany:GE").contains("germany:GH");
        assertThat(network.removedStations())
                .extracting(RemovedStation::getStopId, RemovedStation::getRule, RemovedStation::getGroup)
                .contains(tuple("germany:GE", "germany;route;SEV", "Replacement buses filed under a train type"));
    }

    @Test
    void replacementBusOnATrainRouteIsDroppedByTheVehicleTypeOfItsStops() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "germany");

        assertThat(network.getStation("germany:GV")).isNull();
        assertThat(TestNetwork.neighbors(network, "germany:GK")).doesNotContain("germany:GV").contains("germany:GH");
        assertThat(network.removedStations())
                .extracting(RemovedStation::getStopId, RemovedStation::getRule, RemovedStation::getGroup)
                .contains(tuple("germany:GV", "germany;stop-type;700", "Replacement buses that only their stops mark"));
        assertThat(network.removedStations()).extracting(RemovedStation::getStopId).doesNotContain("germany:GK");
    }

    @Test
    void loadLogsHowManyTripsAVehicleTypeRuleDroppedAndWarnsWhenItDropsNone() throws IOException {
        Logger logger = (Logger) LoggerFactory.getLogger(FeedTripBuilder.class);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        logger.addAppender(logged);
        logger.setAdditive(false);
        logger.setLevel(Level.INFO);
        try {
            GtfsTestFixtures.load(tempDir, "germany");
            GtfsTestFixtures.loadEdited(tempDir.resolve("renamed"), "germany",
                    text -> text.replace("vehicle_type", "renamed_type"));
        } finally {
            logger.detachAppender(logged);
            logger.setAdditive(true);
            logger.setLevel(null);
        }

        assertThat(logged.list).filteredOn(event -> event.getMessage().contains("not-rail rule"))
                .extracting(ILoggingEvent::getLevel, event -> event.getFormattedMessage().strip())
                .containsExactly(tuple(Level.INFO, "not-rail rule germany;stop-type;700 dropped 1 trips"),
                        tuple(Level.WARN, "not-rail rule germany;stop-type;700 dropped no trip"));
    }

    @Test
    void tripCallingAtACoachStopIsDroppedButItsStationKeepsItsTrains() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "france");

        assertThat(network.getStation("france:StopArea:OCE87146100")).isNotNull();
        assertThat(network.getStation("france:StopArea:OCE87146999")).isNull();
        assertThat(TestNetwork.neighbors(network, "france:StopArea:OCE87146100"))
                .doesNotContain("france:StopArea:OCE87146999");
        assertThat(network.removedStations()).extracting(RemovedStation::getStopId, RemovedStation::getName)
                .containsExactly(tuple("france:StopArea:OCE87146999", "Coach Village"));
    }

    @Test
    void metroStopCutsTripsSoThroughTrainsKeepTheirRailPartsAndMetroTripsVanish() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testjapan");

        assertThat(network.getStation("testjapan:JM1")).isNull();
        assertThat(network.getStation("testjapan:JM2")).isNull();
        assertThat(TestNetwork.neighbors(network, "testjapan:JC")).containsExactly("testjapan:JA");
        assertThat(TestNetwork.neighbors(network, "testjapan:JA")).isEmpty();
        assertThat(TestNetwork.neighbors(network, "testjapan:JB")).containsExactly("testjapan:JD");
        assertThat(network.removedStations())
                .extracting(RemovedStation::getStopId, RemovedStation::getRule, RemovedStation::getGroup)
                .contains(
                        tuple("testjapan:JM1", "testjapan;stop;JM1", "Metro stations that through trains also call at"),
                        tuple("testjapan:JM2", "testjapan;stop;JM2", "Metro stations that through trains also call at"));
    }

    @Test
    void metroHopBetweenTwoRailStationsIsCutButTheRestOfTheTripStays() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "testjapan");

        assertThat(TestNetwork.neighbors(network, "testjapan:JB")).containsExactly("testjapan:JD");
        assertThat(TestNetwork.neighbors(network, "testjapan:JD")).isEmpty();
        assertThat(network.getStation("testjapan:JE")).isNull();
        assertThat(network.removedStations()).extracting(RemovedStation::getStopId, RemovedStation::getRule)
                .contains(tuple("testjapan:JE", "testjapan;edge;JE|JD"));
    }
}

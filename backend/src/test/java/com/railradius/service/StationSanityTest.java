package com.railradius.service;

import com.railradius.dto.AppliedStationOverride;
import com.railradius.dto.FlaggedStation;
import com.railradius.dto.StationSanityReport;
import com.railradius.model.Station;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.within;

class StationSanityTest {

    @TempDir
    Path tempDir;

    @Test
    void movedStopMergesWithTheSameStationOfAnotherFeed() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "sigma", "tau");

        List<Station> border = network.stations().stream()
                .filter(station -> station.getId().equals("sigma:SG2") || station.getId().equals("tau:TU1"))
                .toList();
        assertThat(border).hasSize(1);
        assertThat(border.getFirst().getLatitude()).isCloseTo(55.0, within(0.001));
        String borderId = border.getFirst().getId();
        assertThat(TestNetwork.neighbors(network, "sigma:SG1")).contains(borderId);
        assertThat(TestNetwork.neighbors(network, borderId)).contains("sigma:SG3", "sigma:SG6");
    }

    @Test
    void mergeLineFoldsAStopIntoTheNamedStationWhichKeepsItsNameAndPosition() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "sigma", "tau");

        assertThat(network.getStation("tau:TU2")).isNull();
        Station far = network.getStation("sigma:SG6");
        assertThat(far.getName()).isEqualTo("Sigma Far");
        assertThat(far.getLatitude()).isEqualTo(55.0);
        assertThat(TestNetwork.stopsOnTrip(network, "tau:TT1")).endsWith("sigma:SG6");
    }

    @Test
    void flagNamesTheStationItsStopWasMergedIntoNextToTheFeedsOwnStop() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "sigma", "tau");

        String borderId = network.getStation("sigma:SG2") != null ? "sigma:SG2" : "tau:TU1";
        String aliasId = borderId.equals("sigma:SG2") ? "tau:TU1" : "sigma:SG2";
        FlaggedStation alias = flagged("country").stream()
                .filter(flag -> flag.getStopId().equals(aliasId))
                .findFirst().orElseThrow();
        assertThat(alias.getStationId()).isEqualTo(borderId);
        assertThat(alias.getStationName()).isEqualTo(network.getStation(borderId).getName());
        assertThat(flagged("speed").getFirst().getStationId()).isEqualTo("sigma:SG5");
    }

    @Test
    void hiddenStopIsDroppedAndItsTripsRunStraightThrough() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "sigma");

        assertThat(network.getStation("sigma:SG4")).isNull();
        assertThat(TestNetwork.stopsOnTrip(network, "sigma:SGT2")).containsExactly("sigma:SG1", "sigma:SG3");
        assertThat(TestNetwork.neighbors(network, "sigma:SG1")).contains("sigma:SG3");
    }

    @Test
    void appliedOverrideCarriesTheHeadingItStandsUnder() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "sigma");

        assertThat(network.appliedOverrides())
                .filteredOn(applied -> List.of("sigma:SG2", "sigma:SG4").contains(applied.getStopId()))
                .extracting(AppliedStationOverride::getStopId, AppliedStationOverride::getGroup)
                .containsExactlyInAnyOrder(tuple("sigma:SG2", null), tuple("sigma:SG4", "Dropped stops"));
    }

    @Test
    void speedRuleFlagsTheWrongStopButNotItsNeighboursAndLeavesItAsItIs() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "sigma");

        assertThat(flagged("speed")).extracting(FlaggedStation::getStopId).containsExactly("sigma:SG5");
        assertThat(network.getStation("sigma:SG5").getLatitude()).isEqualTo(53.0);
    }

    @Test
    void rangeRuleFlagsCoordinatesThatLieInACountryOnlyWhenSwapped() throws IOException {
        GtfsTestFixtures.network(tempDir, "sigma");

        assertThat(flagged("range")).as("SG8 is checked").extracting(FlaggedStation::getStopId)
                .containsExactly("sigma:SG7");
        assertThat(flagged("country")).extracting(FlaggedStation::getStopId).contains("sigma:SG1");
    }

    @Test
    void reportListsTheAppliedAndUnusedOverridesAndSurvivesARestart() throws IOException {
        GtfsTestFixtures.network(tempDir, "sigma");

        StationSanityReport report = GtfsTestFixtures.stationSanity(tempDir).report();
        assertThat(report.getLoadedAt()).isNotNull();
        assertThat(report.getOverrides()).extracting(o -> o.getStopId() + " " + o.getAction())
                .containsExactlyInAnyOrder("sigma:SG2 move", "sigma:SG4 hide", "sigma:SG8 checked");
        assertThat(report.getUnusedOverrides()).containsExactly("sigma:SG99");
    }

    /** The flags of the report that the last check in tempDir stored, read back as after a restart. */
    private List<FlaggedStation> flagged(String rule) throws IOException {
        return GtfsTestFixtures.stationSanity(tempDir).report().getFlagged().stream()
                .filter(flag -> flag.getRule().equals(rule))
                .toList();
    }
}

package com.railradius.service;

import com.railradius.dto.DebugStation;
import com.railradius.dto.StationLabel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class StationLabelsTest {

    @Test
    void everyStationIsLabelledWithItsIdNameCountryCoordinatesAndEdgeCount(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "alpha", "beta");

        List<StationLabel> labels = StationLabels.of(graph.served());

        assertThat(labels).hasSize(graph.getAllStations().size());
        graph.getAllStations().values().forEach(station -> assertThat(labels).contains(new StationLabel(
                station.getId(), station.getName(), station.getCountry(), station.getLatitude(), station.getLongitude(),
                graph.nextStationCount(station.getId()))));
        assertThat(labels).anyMatch(label -> label.getImportance() > 0);
    }

    @Test
    void theDebugOverlayListsTheStationsWithAnEdgeMostConnectedFirst(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "alpha", "beta");

        List<DebugStation> stations = DebugStations.of(graph);

        assertThat(stations).extracting(DebugStation::getId).containsExactlyInAnyOrderElementsOf(
                graph.getAllStations().keySet().stream().filter(id -> graph.nextStationCount(id) > 0).toList());
        assertThat(stations).extracting(DebugStation::getEdges)
                .isSortedAccordingTo(Comparator.reverseOrder())
                .containsExactlyElementsOf(stations.stream()
                        .map(station -> graph.nextStationCount(station.getId())).toList());
    }

    @Test
    void anEmptyGraphHasNoLabels() {
        assertThat(StationLabels.of(new TransitGraph().served())).isEmpty();
    }
}

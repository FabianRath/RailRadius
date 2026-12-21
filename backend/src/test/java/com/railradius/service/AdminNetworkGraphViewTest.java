package com.railradius.service;

import com.railradius.dto.AdminNetworkGraph;
import com.railradius.dto.AdminNetworkGraph.StationNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

class AdminNetworkGraphViewTest {

    @TempDir
    Path tempDir;

    @Test
    void trainsBothWaysBetweenTwoStationsShareOneConnection() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "kappa");

        AdminNetworkGraph view = new AdminNetworkGraphView(graph, new TrackLines((TrackNetwork) null, 1)).get();

        assertThat(pairs(view)).containsExactlyInAnyOrder(
                "kappa:K1-kappa:K2", "kappa:K2-kappa:K3", "kappa:K4-kappa:K5", "kappa:K6-kappa:K7",
                "kappa:K8-kappa:K9", "kappa:K10-kappa:K8");
        assertThat(view.getStations()).hasSize(10);
    }

    @Test
    void stationsCarryTheirCountry() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "kappa");

        AdminNetworkGraph view = new AdminNetworkGraphView(graph, new TrackLines((TrackNetwork) null, 1)).get();

        assertThat(view.getStations()).extracting(StationNode::getId, StationNode::getCountry)
                .contains(tuple("kappa:K1", "KA"), tuple("kappa:K3", "LA"));
    }

    private static List<String> pairs(AdminNetworkGraph view) {
        return view.getConnections().stream()
                .map(connection -> Stream.of(connection.getFrom(), connection.getTo())
                        .map(index -> view.getStations().get(index).getId())
                        .sorted()
                        .toList())
                .map(ids -> ids.get(0) + "-" + ids.get(1))
                .toList();
    }
}

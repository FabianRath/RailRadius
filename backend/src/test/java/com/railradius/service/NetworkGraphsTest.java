package com.railradius.service;

import com.railradius.dto.NetworkGraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

class NetworkGraphsTest {

    @TempDir
    Path tempDir;

    @Test
    void stationsAreListedAsArraysAndLinksAsPairsOfTheirPositions() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "kappa");

        NetworkGraph network = NetworkGraphs.of(graph.served());
        String json = new JsonMapper().writeValueAsString(network);

        assertThat(network.getStations()).hasSize(10);
        assertThat(network.getLinks()).hasSize(12);
        assertThat(Arrays.stream(network.getLinks()).boxed()).allMatch(position -> position >= 0 && position < 10);
        assertThat(json).startsWith("{\"stations\":[[\"kappa:").contains("\"KA\"]").contains("\"links\":[0,");
    }

    @Test
    void theServedFileIsBuiltOncePerGraph() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "kappa");
        ServedSummaries summaries = new ServedSummaries(graph, new JsonMapper(),
                () -> new StationNameLocalizer(StationNameData.EMPTY));

        ServedSummaries.JsonFile file = summaries.networkGraph();

        assertThat(summaries.networkGraph()).isSameAs(file);
    }
}

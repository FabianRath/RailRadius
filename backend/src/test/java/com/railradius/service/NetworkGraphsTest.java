package com.railradius.service;

import com.railradius.dto.NetworkGraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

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
    void trainsBothWaysBetweenTwoStationsShareOneLink() throws IOException {
        NetworkGraph network = NetworkGraphs.of(GtfsTestFixtures.load(tempDir, "kappa").served());

        assertThat(IntStream.range(0, network.getLinks().length / 2).mapToObj(link ->
                Stream.of(network.getLinks()[2 * link], network.getLinks()[2 * link + 1])
                        .map(position -> network.getStations().get(position).getId())
                        .sorted()
                        .collect(Collectors.joining("-"))))
                .containsExactlyInAnyOrder("kappa:K1-kappa:K2", "kappa:K2-kappa:K3", "kappa:K4-kappa:K5",
                        "kappa:K6-kappa:K7", "kappa:K8-kappa:K9", "kappa:K10-kappa:K8");
    }

    @Test
    void stationsCarryTheirCountry() throws IOException {
        NetworkGraph network = NetworkGraphs.of(GtfsTestFixtures.load(tempDir, "kappa").served());

        assertThat(network.getStations()).extracting(NetworkGraph.Station::getId, NetworkGraph.Station::getCountry)
                .contains(tuple("kappa:K1", "KA"), tuple("kappa:K3", "LA"));
    }

    @Test
    void theServedFileIsBuiltOncePerGraph() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "kappa");
        ServedSummaries summaries = new ServedSummaries(graph, new JsonMapper(),
                () -> new StationNameLocalizer(StationNameData.EMPTY), GtfsTestFixtures.noNetworkLayout());

        ServedSummaries.JsonFile file = summaries.networkGraph();

        assertThat(summaries.networkGraph()).isSameAs(file);
    }
}

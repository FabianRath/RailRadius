package com.railradius.service;

import com.railradius.dto.NetworkGraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class NetworkLayoutsTest {

    @TempDir
    Path tempDir;

    @Test
    void stationsOfTheFileTakeTheirPositionsInTheGraphsOrder() throws IOException {
        // The bytes that scripts/test/graph-layout-test.mjs holds the script to
        try (InputStream in = NetworkLayoutsTest.class.getResourceAsStream("/graph-layout-sample.tsv")) {
            write(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }

        assertThat(positions(graph(new int[] {0, 1}, "kappa:K2", "kappa:K1"))).containsExactly(0, 0, -30, 0);
    }

    @Test
    void aStationTheFileLacksGoesOneLinkFromTheMiddleOfItsNeighbours() throws IOException {
        write("a\t0\t0\nb\t100\t0\nc\t200\t0\n");
        // d between a and c, e beyond d alone
        NetworkGraph graph = graph(new int[] {0, 1, 1, 2, 0, 3, 3, 2, 3, 4}, "a", "b", "c", "d", "e");

        int[] positions = positions(graph);

        // The file's links are 100 long, rounding moves a position by less than 1
        assertThat(distance(positions, 3, 100, 0)).isBetween(99.0, 101.0);
        assertThat(distance(positions, 4, positions[6], positions[7])).isBetween(99.0, 101.0);
        assertThat(positions).startsWith(0, 0, 100, 0, 200, 0).containsExactly(positions(graph));
    }

    @Test
    void aStationNoLongerServedIsLeftOut() throws IOException {
        write("a\t0\t0\ngone\t999\t999\nb\t100\t0\n");

        assertThat(positions(graph(new int[] {0, 1}, "a", "b"))).containsExactly(0, 0, 100, 0);
    }

    @Test
    void partsTheFileKnowsNothingOfGoBelowThePictureApartFromEachOther() throws IOException {
        write("a\t0\t0\nb\t100\t0\n");
        // A part of three and one of two, neither in the file
        NetworkGraph graph = graph(new int[] {0, 1, 2, 3, 4, 5, 5, 6}, "a", "b", "p", "q", "x", "y", "z");

        int[] positions = positions(graph);

        assertThat(IntStream.range(2, 7).map(station -> positions[2 * station + 1])).allMatch(y -> y >= 600);
        for (int first : List.of(2, 3)) {
            for (int other : List.of(4, 5, 6)) {
                assertThat(distance(positions, first, positions[2 * other], positions[2 * other + 1]))
                        .isGreaterThan(500);
            }
        }
        assertThat(distance(positions, 4, positions[10], positions[11])).isBetween(99.0, 101.0);
    }

    @Test
    void aFileThatKnowsNoStationStillGivesEachAPosition() throws IOException {
        write("");

        int[] positions = positions(graph(new int[] {0, 1}, "a", "b"));

        assertThat(distance(positions, 0, positions[2], positions[3])).isBetween(29.0, 31.0);
    }

    @Test
    void aStationWhoseIdHasChangedKeepsItsPosition() throws IOException {
        write("old:a\t40\t50\nb\t100\t0\n");
        MovedStations.write(tempDir.resolve("moved-stations.tsv"), Map.of("old:a", "new:a"));

        assertThat(positions(graph(new int[] {0, 1}, "new:a", "b"))).containsExactly(40, 50, 100, 0);
    }

    @Test
    void thereAreNoPositionsWithoutTheFile() {
        assertThat(layouts().positions(graph(new int[] {0, 1}, "a", "b"))).isEmpty();
    }

    @Test
    void thereAreNoPositionsFromAFileThatIsNoLayout() throws IOException {
        write("a\tleft\t0\n");
        assertThat(layouts().positions(graph(new int[] {0, 1}, "a", "b"))).isEmpty();

        Files.writeString(tempDir.resolve("graph-layout.tsv.gz"), "not gzipped");
        assertThat(layouts().positions(graph(new int[] {0, 1}, "a", "b"))).isEmpty();
    }

    @Test
    void theServedLayoutNamesItsGraphAndChangesWithIt() throws IOException {
        write("kappa:K1\t7\t8\n");
        TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve("first"), "kappa");
        ServedSummaries summaries = new ServedSummaries(graph, new JsonMapper(),
                () -> new StationNameLocalizer(StationNameData.EMPTY), layouts());
        JsonNode first = layout(summaries);
        assertThat(first.get("graph").asString()).isEqualTo(summaries.networkGraph().version());
        assertThat(first.get("positions").size()).isEqualTo(20);

        GtfsTestFixtures.load(tempDir.resolve("second"), "alpha");
        graph.serve(GtfsTestFixtures.binaryCacheStore(tempDir.resolve("second")).load().orElseThrow());

        JsonNode second = layout(summaries);
        assertThat(second.get("graph").asString()).isEqualTo(summaries.networkGraph().version())
                .isNotEqualTo(first.get("graph").asString());
        assertThat(second.get("positions").size())
                .isEqualTo(2 * NetworkGraphs.of(graph.served()).getStations().size());
    }

    private static JsonNode layout(ServedSummaries summaries) {
        return new JsonMapper().readTree(summaries.networkLayout().orElseThrow().json());
    }

    private NetworkLayouts layouts() {
        return new NetworkLayouts(tempDir.resolve("graph-layout.tsv.gz"), tempDir.resolve("moved-stations.tsv"));
    }

    private void write(String lines) throws IOException {
        try (OutputStream out = new GZIPOutputStream(
                Files.newOutputStream(tempDir.resolve("graph-layout.tsv.gz")))) {
            out.write(lines.getBytes(StandardCharsets.UTF_8));
        }
    }

    private int[] positions(NetworkGraph graph) {
        return layouts().positions(graph).orElseThrow();
    }

    private static NetworkGraph graph(int[] links, String... ids) {
        return new NetworkGraph(Stream.of(ids).map(id -> new NetworkGraph.Station(id, id, null)).toList(), links);
    }

    private static double distance(int[] positions, int station, int x, int y) {
        return Math.hypot(positions[2 * station] - x, positions[2 * station + 1] - y);
    }
}

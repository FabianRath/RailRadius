package com.railradius.service;

import com.railradius.dto.StationLabel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;

class ServedSummariesTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void repeatedRequestsGetTheAnswersBuiltOnceForTheServedGraph(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "alpha", "beta");
        ServedSummaries summaries = summaries(graph);

        assertThat(summaries.stationLabels()).isSameAs(summaries.stationLabels());
        assertThat(summaries.stats()).isSameAs(summaries.stats());
        assertThat(summaries.coverage()).isSameAs(summaries.coverage());
    }

    @Test
    void theLabelsAreTheStationLabelsAsJsonAndGzippedJson(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "alpha", "beta");

        ServedSummaries.JsonFile labels = summaries(graph).stationLabels();

        assertThat(parse(labels.json())).isEqualTo(StationLabels.of(graph));
        assertThat(gunzip(labels.gzipped())).isEqualTo(labels.json());
    }

    @Test
    void aNewlyServedGraphGetsNewAnswersAndANewVersion(@TempDir Path dir) throws Exception {
        TransitGraph graph = new TransitGraph();
        ServedSummaries summaries = summaries(graph);
        ServedSummaries.JsonFile emptyLabels = summaries.stationLabels();

        GtfsTestFixtures.dataService(dir, graph, "alpha").loadFromFiles();

        ServedSummaries.JsonFile labels = summaries.stationLabels();
        assertThat(parse(labels.json())).isEqualTo(StationLabels.of(graph)).isNotEmpty();
        assertThat(labels.version()).isNotEqualTo(emptyLabels.version());
        assertThat(summaries.stats()).isEqualTo(graph.getStats());
        assertThat(summaries.coverage()).isEqualTo(new CoverageService(graph).coverage());
    }

    private static ServedSummaries summaries(TransitGraph graph) {
        return new ServedSummaries(graph, new CoverageService(graph), JSON);
    }

    private static List<StationLabel> parse(byte[] json) {
        return JSON.readValue(json, new TypeReference<>() {
        });
    }

    private static byte[] gunzip(byte[] gzipped) throws IOException {
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(gzipped))) {
            return in.readAllBytes();
        }
    }
}

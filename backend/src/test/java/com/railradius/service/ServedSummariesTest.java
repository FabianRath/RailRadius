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
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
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
    }

    @Test
    void theLabelsAreTheStationLabelsAsJsonAndGzippedJson(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "alpha", "beta");

        ServedSummaries.JsonFile labels = summaries(graph).stationLabels();

        assertThat(parse(labels.json())).isEqualTo(StationLabels.of(graph.served()));
        assertThat(gunzip(labels.gzipped())).isEqualTo(labels.json());
    }

    @Test
    void eachRegionGetsTheLabelsOfItsOwnStations(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.loadWithWorldBorders(dir, "alpha", "testamerica");
        ServedSummaries summaries = summaries(graph);

        List<StationLabel> europe = parse(summaries.stationLabels("europe").orElseThrow().json());
        List<StationLabel> america = parse(summaries.stationLabels("north-america").orElseThrow().json());

        assertThat(europe).isNotEmpty().allMatch(label -> label.getId().startsWith("alpha:"));
        assertThat(america).isNotEmpty().allMatch(label -> label.getId().startsWith("testamerica:"));
        assertThat(parse(summaries.stationLabels().json())).containsExactlyInAnyOrderElementsOf(
                Stream.concat(europe.stream(), america.stream()).toList());
        assertThat(summaries.stationLabels("europe")).containsSame(summaries.stationLabels("europe").orElseThrow());
        assertThat(summaries.stationLabels("oceania")).isEmpty();
    }

    @Test
    void aNewlyServedGraphGetsNewAnswersAndANewVersion(@TempDir Path dir) throws Exception {
        TransitGraph graph = new TransitGraph();
        ServedSummaries summaries = summaries(graph);
        ServedSummaries.JsonFile emptyLabels = summaries.stationLabels();

        GtfsTestFixtures.dataService(dir, graph, "alpha").loadFromFiles();

        ServedSummaries.JsonFile labels = summaries.stationLabels();
        assertThat(parse(labels.json())).isEqualTo(StationLabels.of(graph.served())).isNotEmpty();
        assertThat(labels.version()).isNotEqualTo(emptyLabels.version());
        assertThat(summaries.stats()).isEqualTo(TransitGraph.statsOf(graph.served()));
        assertThat(summaries.coverage(NetworkMode.LIVE).getCountries())
                .isEqualTo(GtfsTestFixtures.countries(graph, NetworkMode.LIVE));
    }

    private static ServedSummaries summaries(TransitGraph graph) {
        return summaries(graph, StationNameData.EMPTY);
    }

    private static ServedSummaries summaries(TransitGraph graph, StationNameData nameData) {
        return new ServedSummaries(graph, JSON, () -> new StationNameLocalizer(nameData),
                GtfsTestFixtures.noNetworkLayout());
    }

    @Test
    void aStationsRegionIsLabelledOnlyForTheCurrentVersionOfItsLabels(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "alpha", "beta");
        String current = summaries(graph).stationLabels(NetworkRegions.OTHER).orElseThrow().version();
        ServedSummaries summaries = summaries(graph);

        assertThat(summaries.labelledRegion("alpha:A1", current)).as("not built yet").isEmpty();
        summaries.stationLabels();

        assertThat(summaries.labelledRegion("alpha:A1", current)).contains(NetworkRegions.OTHER);
        assertThat(summaries.labelledRegion("alpha:A1", null)).isEmpty();
        assertThat(summaries.labelledRegion("alpha:A1", "0123456789abcdef")).isEmpty();
        assertThat(summaries.labelledRegion("nope", current)).isEmpty();
    }

    @Test
    void stationNamesAreServedPerLanguageOfTheNameDataAndRomanizedForAnyOther(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "omega");
        ServedSummaries summaries = summaries(graph, new StationNameData(List.of("de", "en"),
                List.of(new StationNameData.Place("Köln", 60.0, 40.0, true, Map.of("en", "Cologne"))), List.of()));

        assertThat(JSON.readValue(summaries.stationNames("en").json(), Map.class))
                .isEqualTo(Map.of("omega:O1", "Cologne Hbf", "omega:O6", "Beograd tsentar"));
        assertThat(JSON.readValue(summaries.stationNames("de").json(), Map.class))
                .isEqualTo(Map.of("omega:O6", "Beograd tsentar"));
        assertThat(summaries.stationNames("fr")).isSameAs(summaries.stationNames("unknown"));
        assertThat(summaries.stationNames("en")).isSameAs(summaries.stationNames("en"));
    }

    @Test
    void theNameDataIsReadOnceForAllTheAnswersOfAServedGraph(@TempDir Path dir) throws Exception {
        AtomicInteger reads = new AtomicInteger();
        ServedSummaries summaries = new ServedSummaries(GtfsTestFixtures.load(dir, "omega"), JSON, () -> {
            reads.incrementAndGet();
            return new StationNameLocalizer(StationNameData.EMPTY);
        }, GtfsTestFixtures.noNetworkLayout());

        summaries.stationNames("en");
        summaries.stationNames("de");
        summaries.coverage(NetworkMode.LIVE);

        assertThat(reads).hasValue(1);
    }

    @Test
    void stationsOfLinesWithoutTimetableAreNamedInAnAnswerOfTheirOwn(@TempDir Path dir) throws Exception {
        UntimedLineData lines = new UntimedLineData(List.of(
                new UntimedLineData.Stop(1, "Alpha Central", 48.2010, 16.2010),
                new UntimedLineData.Stop(2, "Мост", 48.2100, 16.1000)),
                List.of(new UntimedLineData.Line("S7", null, null, null, List.of(0, 1))));
        TransitGraph graph = GtfsTestFixtures.loadWithUntimedLines(dir, lines, "alpha");

        ServedSummaries summaries = summaries(graph);

        assertThat(JSON.readValue(summaries.untimedStationNames("en").json(), Map.class))
                .isEqualTo(Map.of("osm:2", "Most"));
        assertThat(JSON.readValue(summaries.stationNames("en").json(), Map.class)).isEmpty();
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

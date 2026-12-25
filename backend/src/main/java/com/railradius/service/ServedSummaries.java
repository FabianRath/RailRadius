package com.railradius.service;

import com.railradius.dto.Coverage;
import com.railradius.dto.StationLabel;
import com.railradius.util.BestGzipOutputStream;
import com.railradius.util.ContentVersion;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The public answers that go over every station: built once per served graph, as they change only with it, and not
 * on each request, which anyone could repeat without limit (GHSA-5j94-x6fm-55g4).
 */
@Service
@RequiredArgsConstructor
public class ServedSummaries {

    // No language of the name data, so names are only romanized
    private static final String ROMANIZED_ONLY = "";

    private final TransitGraph transitGraph;
    private final CoverageService coverageService;
    private final JsonMapper jsonMapper;
    private final StationNameLocalizer stationNameLocalizer;
    private volatile Summaries summaries;

    /**
     * A JSON answer ready to send, also gzipped, named by its content's version.
     *
     * @param version {@link ContentVersion} of the JSON, the same for the same data, so it serves as the ETag
     */
    public record JsonFile(byte[] json, byte[] gzipped, String version) {}

    // The graph they were built for, which a reload replaces as a whole
    // stationNames by language of the name data, romanizedNames for any other language
    private record Summaries(ServedGraph graph, Map<String, Object> stats, Map<NetworkMode, Coverage> coverages,
                             JsonFile stationLabels, Map<String, JsonFile> regionLabels,
                             Map<String, JsonFile> stationNames, JsonFile romanizedNames) {}

    public Map<String, Object> stats() {
        return current().stats();
    }

    public Coverage coverage(NetworkMode mode) {
        return current().coverages().get(mode);
    }

    /** {@link StationLabels} of every station, several MB of JSON on the full data. */
    public JsonFile stationLabels() {
        return current().stationLabels();
    }

    /**
     * {@link StationLabels} of the stations of one region (#257), named as {@code /browser-data} lists them, so a page
     * downloads only the names of the regions it shows; empty for a region without stations with coordinates.
     */
    public Optional<JsonFile> stationLabels(String region) {
        return Optional.ofNullable(current().regionLabels().get(region));
    }

    /**
     * The station's region if the version is that of its current {@link #stationLabels(String)}; empty for any other
     * version, an unknown station, and until the first request for labels has built them, as a search doesn't wait
     * for that.
     */
    public Optional<String> labelledRegion(String stationId, String labelsVersion) {
        Summaries known = summaries;
        if (known == null || known.graph() != transitGraph.served()) return Optional.empty();
        if (!known.graph().stations().containsKey(stationId)) return Optional.empty();
        String region = StoreRegion.regionOf(known.graph(), stationId);
        JsonFile labels = known.regionLabels().get(region);
        return labels != null && labels.version().equals(labelsVersion) ? Optional.of(region) : Optional.empty();
    }

    /**
     * Station ID → its name in the language, for each station whose name differs there (#205); for a language the
     * name data lacks, the names romanized only.
     */
    public JsonFile stationNames(String language) {
        Summaries known = current();
        return known.stationNames().getOrDefault(language, known.romanizedNames());
    }

    private Summaries current() {
        Summaries known = summaries;
        if (known != null && known.graph() == transitGraph.served()) return known;
        return build();
    }

    // One at a time, so a burst of requests after a reload builds them once, not once per request
    private synchronized Summaries build() {
        ServedGraph graph = transitGraph.served();
        Summaries known = summaries;
        if (known != null && known.graph() == graph) return known;
        // Built from the graph served now; should a reload replace it meanwhile, the next request builds again
        Map<String, JsonFile> stationNames = new HashMap<>();
        for (String language : stationNameLocalizer.languages()) {
            stationNames.put(language, stationNamesFile(graph, language));
        }
        Map<NetworkMode, Coverage> coverages = new EnumMap<>(NetworkMode.class);
        for (NetworkMode mode : NetworkMode.values()) {
            coverages.put(mode, coverageService.coverage(mode));
        }
        List<StationLabel> labels = StationLabels.of(transitGraph);
        Summaries built = new Summaries(graph, transitGraph.getStats(), Map.copyOf(coverages),
                jsonFile(jsonMapper.writeValueAsBytes(labels)), regionLabels(graph, labels), Map.copyOf(stationNames),
                stationNamesFile(graph, ROMANIZED_ONLY));
        summaries = built;
        return built;
    }

    private Map<String, JsonFile> regionLabels(ServedGraph graph, List<StationLabel> labels) {
        Map<String, List<StationLabel>> byRegion = labels.stream()
                .collect(Collectors.groupingBy(label -> StoreRegion.regionOf(graph, label.getId())));
        return byRegion.entrySet().stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                entry -> jsonFile(jsonMapper.writeValueAsBytes(entry.getValue()))));
    }

    private JsonFile stationNamesFile(ServedGraph graph, String language) {
        return jsonFile(jsonMapper.writeValueAsBytes(stationNameLocalizer.names(graph.stations().values(), language)));
    }

    private static JsonFile jsonFile(byte[] json) {
        ByteArrayOutputStream gzipped = new ByteArrayOutputStream(json.length);
        try (OutputStream out = new BestGzipOutputStream(gzipped)) {
            out.write(json);
        } catch (IOException e) {
            throw new UncheckedIOException("Gzip in memory failed", e);
        }
        return new JsonFile(json, gzipped.toByteArray(), ContentVersion.of(json));
    }
}

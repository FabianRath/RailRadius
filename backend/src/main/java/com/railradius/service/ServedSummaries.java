package com.railradius.service;

import com.railradius.dto.Coverage;
import com.railradius.dto.NetworkGraph;
import com.railradius.dto.NetworkLayout;
import com.railradius.dto.StationLabel;
import com.railradius.dto.TimetableEnd;
import com.railradius.model.Station;
import com.railradius.util.BestGzipOutputStream;
import com.railradius.util.ContentVersion;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The public answers that go over every station: built once per served graph, as they change only with it, and not
 * on each request, which anyone could repeat without limit (GHSA-5j94-x6fm-55g4).
 */
@Slf4j
@Service
public class ServedSummaries {

    // No language of the name data, so names are only romanized
    private static final String ROMANIZED_ONLY = "";

    private final TransitGraph transitGraph;
    private final JsonMapper jsonMapper;
    // Asked once per build and not kept, as the name data is needed only then
    private final Supplier<StationNameLocalizer> nameLocalizer;
    private final NetworkLayouts networkLayouts;
    private volatile Summaries summaries;
    private GraphFile allLabels;
    private NetworkFiles network;

    private record GraphFile(WeakReference<ServedGraph> graph, JsonFile file) {}

    // The graph and its layout, built together, as the layout is in the order of the graph's stations
    private record NetworkFiles(WeakReference<ServedGraph> graph, JsonFile file, Optional<JsonFile> layout) {}

    @Autowired
    public ServedSummaries(TransitGraph transitGraph, JsonMapper jsonMapper,
                           @Value(StationNameLocalizer.FILE_SETTING) String namesFile, NetworkLayouts networkLayouts) {
        this(transitGraph, jsonMapper, () -> StationNameLocalizer.read(Path.of(namesFile)), networkLayouts);
    }

    ServedSummaries(TransitGraph transitGraph, JsonMapper jsonMapper, Supplier<StationNameLocalizer> nameLocalizer,
                    NetworkLayouts networkLayouts) {
        this.transitGraph = transitGraph;
        this.jsonMapper = jsonMapper;
        this.nameLocalizer = nameLocalizer;
        this.networkLayouts = networkLayouts;
    }

    /**
     * A JSON answer ready to send, also gzipped, named by its content's version.
     *
     * @param version {@link ContentVersion} of the JSON, the same for the same data, so it serves as the ETag
     */
    public record JsonFile(byte[] json, byte[] gzipped, String version) {}

    // The graph they were built for, which a reload replaces as a whole; weakly, so that a replaced one can go
    // countryLastDays from CoverageService; stationNames by language of the name data, romanizedNames for any other
    // language, and the same two of the stations that only lines without timetable serve
    private record Summaries(WeakReference<ServedGraph> graph, Map<String, Object> stats,
                             Map<NetworkMode, Map<String, Integer>> countryLastDays,
                             Map<String, JsonFile> regionLabels, Map<String, JsonFile> stationNames,
                             JsonFile romanizedNames, Map<String, JsonFile> untimedStationNames,
                             JsonFile romanizedUntimedNames) {}

    /**
     * Builds the summaries of the served graph off the caller's thread, so the first visitor after a start or reload
     * does not wait for them. A request that comes meanwhile waits for this build instead of starting its own.
     */
    @Async
    public CompletableFuture<Void> prepare() {
        current();
        networkGraph();
        return CompletableFuture.completedFuture(null);
    }

    public Map<String, Object> stats() {
        return current().stats();
    }

    /** As of today: a country goes once its trains have run, also without a load of new data (#401). */
    public Coverage coverage(NetworkMode mode) {
        return CoverageService.on(transitGraph.todayEpochDay(), current().countryLastDays().get(mode));
    }

    /**
     * Whether the trains the mode rides from the station have all run (#401), and whether those of its whole country
     * have; empty for an unknown station.
     */
    public Optional<TimetableEnd> timetableEnd(String stationId, NetworkMode mode) {
        ServedGraph served = transitGraph.served();
        Station station = served.station(stationId);
        if (station == null) return Optional.empty();
        int today = transitGraph.todayEpochDay();
        // Of a city the last of its stations' (#423)
        OptionalInt lastDay = served.startStationIds(stationId).stream()
                .flatMapToInt(id -> TimetableEnds.from(served, id, mode, today).stream()).max();
        if (lastDay.isEmpty() || lastDay.getAsInt() >= today) return Optional.of(new TimetableEnd());
        Integer countryLastDay = current().countryLastDays().get(mode).get(station.getCountry());
        boolean countryEnded = countryLastDay != null && countryLastDay < today;
        return Optional.of(TimetableEnd.builder()
                .lastDay(LocalDate.ofEpochDay(countryEnded ? countryLastDay : lastDay.getAsInt()))
                .country(countryEnded ? station.getCountry() : null)
                .build());
    }

    /**
     * {@link StationLabels} of every station, several MB of JSON on the full data. Built on the first request only, as
     * a page asks for it only when {@code /browser-data} fails.
     */
    public synchronized JsonFile stationLabels() {
        // The other summaries first, as for every other request: the regions' labels versions come with them
        current();
        allLabels = ofServedGraph(allLabels, StationLabels::of);
        return allLabels.file();
    }

    /** The {@link NetworkGraphs graph} of stations and links (#466), several MB of JSON on the full data. */
    public JsonFile networkGraph() {
        return network().file();
    }

    /** Where the graph's stations lie in the picture of the whole network (#488); empty without its layout file. */
    public Optional<JsonFile> networkLayout() {
        return network().layout();
    }

    private synchronized NetworkFiles network() {
        ServedGraph served = transitGraph.served();
        if (network != null && network.graph().get() == served) return network;
        NetworkGraph graph = NetworkGraphs.of(served);
        JsonFile file = jsonFile(jsonMapper.writeValueAsBytes(graph));
        Optional<JsonFile> layout = networkLayouts.positions(graph).map(positions ->
                jsonFile(jsonMapper.writeValueAsBytes(new NetworkLayout(file.version(), positions))));
        network = new NetworkFiles(new WeakReference<>(served), file, layout);
        return network;
    }

    /** The file if it is of the served graph, else its content built anew. */
    private GraphFile ofServedGraph(GraphFile known, Function<ServedGraph, Object> content) {
        ServedGraph served = transitGraph.served();
        if (known != null && known.graph().get() == served) return known;
        return new GraphFile(new WeakReference<>(served),
                jsonFile(jsonMapper.writeValueAsBytes(content.apply(served))));
    }

    /**
     * {@link StationLabels} of the stations of one region (#257), named as {@code /browser-data} lists them, so a page
     * downloads only the names of the regions it shows; empty for a region without stations with coordinates.
     */
    public Optional<JsonFile> stationLabels(String region) {
        return Optional.ofNullable(current().regionLabels().get(region));
    }

    /**
     * The station's or city's region if the version is that of its current {@link #stationLabels(String)}; empty for any
     * other version, an unknown station, and until the served graph's summaries are built, as a search doesn't wait for
     * that.
     */
    public Optional<String> labelledRegion(String stationId, String labelsVersion) {
        Summaries known = summaries;
        ServedGraph served = transitGraph.served();
        if (known == null || known.graph().get() != served) return Optional.empty();
        if (!served.stations().containsKey(served.startStationIds(stationId).getFirst())) return Optional.empty();
        String region = StoreRegion.regionOf(served, stationId);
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

    /**
     * {@link #stationNames(String)} of the stations that only lines without timetable serve (#297): far more names than
     * all others, and only the network reach shows them.
     */
    public JsonFile untimedStationNames(String language) {
        Summaries known = current();
        return known.untimedStationNames().getOrDefault(language, known.romanizedUntimedNames());
    }

    private Summaries current() {
        Summaries known = summaries;
        if (known != null && known.graph().get() == transitGraph.served()) return known;
        return build();
    }

    // One at a time, so a burst of requests after a reload builds them once, not once per request
    private synchronized Summaries build() {
        ServedGraph graph = transitGraph.served();
        Summaries known = summaries;
        if (known != null && known.graph().get() == graph) return known;
        // Built from the graph served now; should a reload replace it meanwhile, the next call builds again
        long startMs = System.currentTimeMillis();
        StationNameLocalizer localizer = nameLocalizer.get();
        // The cities (#423) are named with the timetables' stations, as every mode can start from them
        List<Station> timetabled = Stream.concat(graph.stations().values().stream(),
                graph.cities().all().stream().map(City::place)).toList();
        Collection<Station> untimed = graph.lines().addedStations();
        Map<String, JsonFile> stationNames = new HashMap<>();
        Map<String, JsonFile> untimedNames = new HashMap<>();
        for (String language : localizer.languages()) {
            stationNames.put(language, stationNamesFile(timetabled, localizer, language));
            untimedNames.put(language, stationNamesFile(untimed, localizer, language));
        }
        Summaries built = new Summaries(new WeakReference<>(graph), TransitGraph.statsOf(graph),
                CoverageService.lastDays(graph, transitGraph.todayEpochDay()),
                regionLabels(graph, StationLabels.of(graph)), Map.copyOf(stationNames),
                stationNamesFile(timetabled, localizer, ROMANIZED_ONLY), Map.copyOf(untimedNames),
                stationNamesFile(untimed, localizer, ROMANIZED_ONLY));
        summaries = built;
        log.info("Served summaries built in {} ms", System.currentTimeMillis() - startMs);
        return built;
    }

    private Map<String, JsonFile> regionLabels(ServedGraph graph, List<StationLabel> labels) {
        Map<String, List<StationLabel>> byRegion = labels.stream()
                .collect(Collectors.groupingBy(label -> StoreRegion.regionOf(graph, label.getId())));
        return byRegion.entrySet().stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                entry -> jsonFile(jsonMapper.writeValueAsBytes(entry.getValue()))));
    }

    private JsonFile stationNamesFile(Collection<Station> stations, StationNameLocalizer localizer, String language) {
        return jsonFile(jsonMapper.writeValueAsBytes(localizer.names(stations, language)));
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

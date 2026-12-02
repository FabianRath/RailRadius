package com.railradius.service;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Gathers what station names in other languages are made from (#205), run by scripts/station-names.sh: the places
 * (city, town, village) and stations of OSM, read from the names copies of the extracts that scripts/rail-extract.sh
 * writes, and the Wikipedia titles of the cities and towns, brought up to date in their cache. Reads the extracts
 * locally instead of querying Overpass, and asks Wikidata only for what the cache lacks: the prototype's hour of
 * network waits.
 */
@Slf4j
public final class StationNameSources {

    /** What an OSM node with a name is, for the station names. */
    enum Kind { CITY, TOWN, VILLAGE, STATION }

    /**
     * @param namesByLanguage its name:&lt;language&gt; tags, by language ("de" -> "Mailand")
     * @param wikidataId      its Wikidata item ("Q490"), empty if it has none
     */
    record NamedNode(Kind kind, int latE7, int lonE7, String name, Map<String, String> namesByLanguage,
                     Optional<String> wikidataId) {
    }

    private static final Map<String, Kind> PLACES = Map.of("city", Kind.CITY, "town", Kind.TOWN, "village",
            Kind.VILLAGE);
    private static final Set<String> STATIONS = Set.of("station", "halt");
    // Only cities and towns, as in the prototype whose names #205 measured
    private static final Set<Kind> TITLED = Set.of(Kind.CITY, Kind.TOWN);
    private static final String NAME = "name", NAME_PREFIX = "name:", WIKIDATA = "wikidata", RAILWAY = "railway",
            PLACE = "place";
    private static final Pattern WIKIDATA_ID = Pattern.compile("Q[1-9][0-9]*");

    private StationNameSources() {
    }

    /** Arguments: the Wikipedia title cache, the languages comma-separated, then one or more names copies. */
    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length < 3) {
            throw new IllegalArgumentException(
                    "Usage: StationNameSources <titles.json> <language,...> <extract.names.osm.pbf>...");
        }
        Path cacheFile = Path.of(args[0]);
        List<String> languages = List.of(args[1].split(","));
        List<Path> extracts = Arrays.stream(args, 2, args.length).map(Path::of).toList();
        long startMs = System.currentTimeMillis();
        List<NamedNode> nodes = read(extracts);
        long readMs = System.currentTimeMillis() - startMs;
        List<String> wikidataIds = titledWikidataIds(nodes);
        WikipediaTitles titles = WikipediaTitles.read(cacheFile);
        LocalDate today = LocalDate.now();
        List<String> due = titles.due(wikidataIds, languages, today);
        try {
            new WikidataSitelinks().fetch(due, languages,
                    (id, byLanguage) -> titles.put(id, today, languages, byLanguage));
        } finally {
            // Also after a failed fetch, so a rerun asks only for the rest
            titles.write(cacheFile);
        }
        Map<Kind, Long> counts = new EnumMap<>(Kind.class);
        nodes.forEach(node -> counts.merge(node.kind(), 1L, Long::sum));
        log.info("Station name sources: {} from {} extracts in {} s; {} cities and towns with a Wikidata item, {} "
                        + "fetched, in {} s in all", counts, extracts.size(), readMs / 1000, wikidataIds.size(),
                due.size(), (System.currentTimeMillis() - startMs) / 1000);
        languages.forEach(language -> log.info("Wikipedia titles in {}: {} of {}", language,
                wikidataIds.stream().filter(id -> titles.title(id, language).isPresent()).count(),
                wikidataIds.size()));
    }

    /** The named places and stations of the extracts; a node in several (neighbouring countries' overlap) once. */
    static List<NamedNode> read(List<Path> extracts) throws IOException {
        Map<Long, NamedNode> byId = new LinkedHashMap<>();
        for (Path extract : extracts) {
            OsmPbfReader.readTaggedNodes(extract, (id, latE7, lonE7, tags) ->
                    namedNode(latE7, lonE7, tags).ifPresent(node -> byId.putIfAbsent(id, node)));
        }
        return List.copyOf(byId.values());
    }

    /** The Wikidata items of the cities and towns, whose Wikipedia titles the names are made from. */
    static List<String> titledWikidataIds(List<NamedNode> nodes) {
        return nodes.stream().filter(node -> TITLED.contains(node.kind())).map(NamedNode::wikidataId)
                .flatMap(Optional::stream).distinct().sorted().toList();
    }

    private static Optional<NamedNode> namedNode(int latE7, int lonE7, Map<String, String> tags) {
        String name = tags.get(NAME);
        // getOrDefault: Set.of and Map.of throw on null
        Kind kind = STATIONS.contains(tags.getOrDefault(RAILWAY, "")) ? Kind.STATION
                : PLACES.get(tags.getOrDefault(PLACE, ""));
        if (name == null || kind == null) return Optional.empty();
        Map<String, String> namesByLanguage = new HashMap<>();
        tags.forEach((key, value) -> {
            if (key.startsWith(NAME_PREFIX)) namesByLanguage.put(key.substring(NAME_PREFIX.length()), value);
        });
        Optional<String> wikidataId = Optional.ofNullable(tags.get(WIKIDATA)).map(String::strip)
                .filter(id -> WIKIDATA_ID.matcher(id).matches());
        return Optional.of(new NamedNode(kind, latE7, lonE7, name, Map.copyOf(namesByLanguage), wikidataId));
    }
}

package com.railradius.service;

import com.railradius.util.ContentVersion;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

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
    // A bracket, a comma part or a canton code at the end of a title, which tell places of one name apart
    private static final Pattern TITLE_SUFFIX = Pattern.compile(" \\([^)]*\\)$|, .*$| [A-Z]{2}$");
    private static final double DEGREES_E7 = 1e7;
    // For a station OSM names in Latin letters but not in the language: English, then pinyin, as any Latin name reads
    // better than Han on a German page (#205: 44 Chinese stations kept theirs)
    private static final List<String> LATIN_NAME_FALLBACKS = List.of("en", "zh-Latn-pinyin", "zh_pinyin", "zh-Latn");

    private StationNameSources() {
    }

    /**
     * Arguments: the Wikipedia title cache, the station name data to write, the languages comma-separated, then one
     * or more names copies. Does nothing when the data was built from the same and no title is due for a refresh.
     */
    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length < 4) {
            throw new IllegalArgumentException("Usage: StationNameSources <titles.json> <station-names.json> "
                    + "<language,...> <extract.names.osm.pbf>...");
        }
        Path cacheFile = Path.of(args[0]);
        Path dataFile = Path.of(args[1]);
        List<String> languages = List.of(args[2].split(","));
        List<Path> extracts = Arrays.stream(args, 3, args.length).map(Path::of).toList();
        try (var _ = BuildLock.hold(dataFile)) {
            build(cacheFile, dataFile, languages, extracts);
        }
    }

    private static void build(Path cacheFile, Path dataFile, List<String> languages, List<Path> extracts)
            throws IOException, InterruptedException {
        LocalDate today = LocalDate.now();
        BuildStamp stamp = BuildStamp.of(StationNameSources.class).value("languages", languages).files(extracts);
        // The title cache is read and written: the titles as the last run left them
        List<Path> files = List.of(dataFile, BuildInfo.fileOf(dataFile), cacheFile);
        if (stamp.isOf(files, today)) {
            log.info("Station name data in {} is up to date", dataFile);
            return;
        }
        long startMs = System.currentTimeMillis();
        List<NamedNode> nodes = read(extracts);
        long readMs = System.currentTimeMillis() - startMs;
        List<String> wikidataIds = titledWikidataIds(nodes);
        WikipediaTitles titles = WikipediaTitles.read(cacheFile);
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
        StationNameData data = data(nodes, titles, languages);
        data.write(dataFile);
        BuildInfo.write(dataFile, ContentVersion.sha256(List.of(dataFile)), extracts);
        stamp.write(files, titles.freshUntil(wikidataIds));
        log.info("Station name data: {} places named otherwise, {} stations with a Latin name, in {}",
                data.places().size(), data.stations().size(), dataFile);
    }

    /**
     * The places whose Wikipedia title in a language differs from their name, and the stations whose name can't be
     * romanized that OSM names in Latin letters.
     */
    static StationNameData data(List<NamedNode> nodes, WikipediaTitles titles, List<String> languages) {
        List<StationNameData.Place> places = new ArrayList<>();
        List<StationNameData.OsmStation> stations = new ArrayList<>();
        for (NamedNode node : nodes) {
            Map<String, String> names = node.kind() == Kind.STATION ? latinNames(node, languages)
                    : titledNames(node, titles, languages);
            if (names.isEmpty()) continue;
            if (node.kind() == Kind.STATION) {
                stations.add(new StationNameData.OsmStation(degrees(node.latE7()), degrees(node.lonE7()), names));
            } else {
                places.add(new StationNameData.Place(node.name(), degrees(node.latE7()), degrees(node.lonE7()),
                        node.kind() == Kind.CITY, names));
            }
        }
        return new StationNameData(languages, places, stations);
    }

    /**
     * Per language, the station's name:&lt;language&gt; tag with a Latin letter, else the first such of
     * {@link #LATIN_NAME_FALLBACKS}, if its own name has none and is in a script that {@link Romanization} has no
     * system for (Han).
     */
    private static Map<String, String> latinNames(NamedNode node, List<String> languages) {
        if (Romanization.hasLatinLetter(Romanization.romanize(node.name(), null))) return Map.of();
        Map<String, String> names = new HashMap<>();
        for (String language : languages) {
            Stream.concat(Stream.of(language), LATIN_NAME_FALLBACKS.stream())
                    .map(node.namesByLanguage()::get)
                    .filter(name -> name != null && Romanization.hasLatinLetter(name))
                    .findFirst()
                    .ifPresent(name -> names.put(language, name));
        }
        return names;
    }

    /**
     * A city's or town's Wikipedia titles that pass {@link #checkedTitle} and are another name, not a part of its
     * name ("Bleiburg" of "Bleiburg/Pliberk") nor its name told apart from others ("Feldkirchen in Kärnten").
     */
    private static Map<String, String> titledNames(NamedNode node, WikipediaTitles titles, List<String> languages) {
        if (!TITLED.contains(node.kind()) || node.wikidataId().isEmpty()) return Map.of();
        Map<String, String> names = new HashMap<>();
        for (String language : languages) {
            titles.title(node.wikidataId().get(), language).flatMap(title -> checkedTitle(node, title))
                    .filter(title -> !oneContainsTheOther(title, node.name()))
                    .ifPresent(title -> names.put(language, title));
        }
        return names;
    }

    /**
     * The title as one of the place's own OSM names, or with its suffix ("Neuchâtel (Stadt)", "Küssnacht SZ") cut
     * off; empty if neither is. OSM confirms that its node and the Wikidata item are the same place (#205 found ~8
     * per language linked to a neighbour, Niederstetten to Oberstetten); Wikipedia picks the name in use among the
     * names OSM lists, which include historical ones.
     */
    static Optional<String> checkedTitle(NamedNode node, String title) {
        Set<String> osmNames = new HashSet<>(node.namesByLanguage().values());
        osmNames.add(node.name());
        return Stream.of(title, TITLE_SUFFIX.matcher(title).replaceFirst("")).filter(osmNames::contains).findFirst();
    }

    // As whole words: "Milan" is another name than "Milano"
    private static boolean oneContainsTheOther(String one, String other) {
        return StationNameLocalizer.word(other).matcher(one).find()
                || StationNameLocalizer.word(one).matcher(other).find();
    }

    private static double degrees(int e7) {
        return e7 / DEGREES_E7;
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

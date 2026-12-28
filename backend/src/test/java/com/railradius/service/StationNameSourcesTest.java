package com.railradius.service;

import com.railradius.service.StationNameSources.Kind;
import com.railradius.service.StationNameSources.NamedNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.railradius.service.OsmPbfTestFiles.DATA_BLOB;
import static com.railradius.service.OsmPbfTestFiles.HEADER_BLOB;
import static com.railradius.service.OsmPbfTestFiles.block;
import static com.railradius.service.OsmPbfTestFiles.dense;
import static com.railradius.service.OsmPbfTestFiles.zlibBlob;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

class StationNameSourcesTest {

    private static final List<String> STRINGS = List.of("", "name", "place", "railway", "wikidata", "name:de",
            "name:en", "city", "town", "village", "hamlet", "station", "halt", "Milano", "Mailand", "Q490", "Monza",
            "Q42", "Lecco", "Milano Centrale", "Ospitaletto", "not an id", "Cascina", "platform");
    private static final int NAME = 1, PLACE = 2, RAILWAY = 3, WIKIDATA = 4, NAME_DE = 5, NAME_EN = 6;
    private static final int CITY = 7, TOWN = 8, VILLAGE = 9, HAMLET = 10, STATION = 11, HALT = 12;
    private static final int MILANO = 13, MAILAND = 14, Q490 = 15, MONZA = 16, Q42 = 17, LECCO = 18;
    private static final int CENTRALE = 19, OSPITALETTO = 20, NOT_AN_ID = 21, CASCINA = 22, PLATFORM = 23;

    private static final List<String> LANGUAGES = List.of("de", "en");

    @TempDir
    Path tempDir;

    @Test
    void placesAndStationsAreReadWithTheirNamesInOtherLanguagesAndTheirWikidataItem() throws IOException {
        Path extract = extract("italy", new long[] {1, 2, 3, 4, 5, 6, 7},
                NAME, MILANO, PLACE, CITY, NAME_DE, MAILAND, WIKIDATA, Q490, 0,
                NAME, MONZA, PLACE, TOWN, WIKIDATA, Q42, 0,
                NAME, LECCO, PLACE, VILLAGE, WIKIDATA, NOT_AN_ID, 0,
                NAME, CENTRALE, RAILWAY, STATION, NAME_EN, MILANO, 0,
                NAME, OSPITALETTO, RAILWAY, HALT, 0,
                // Neither a place we use nor a station, and a place without a name
                NAME, CASCINA, PLACE, HAMLET, 0,
                PLACE, TOWN, RAILWAY, PLATFORM, 0);

        List<NamedNode> nodes = StationNameSources.read(List.of(extract));

        assertThat(nodes).extracting(NamedNode::kind, NamedNode::name, NamedNode::namesByLanguage,
                NamedNode::wikidataId).containsExactly(
                tuple(Kind.CITY, "Milano", Map.of("de", "Mailand"), Optional.of("Q490")),
                tuple(Kind.TOWN, "Monza", Map.of(), Optional.of("Q42")),
                tuple(Kind.VILLAGE, "Lecco", Map.of(), Optional.empty()),
                tuple(Kind.STATION, "Milano Centrale", Map.of("en", "Milano"), Optional.empty()),
                tuple(Kind.STATION, "Ospitaletto", Map.of(), Optional.empty()));
        assertThat(nodes.getFirst().latE7()).isEqualTo(450_000_001);
    }

    @Test
    void aNodeInTwoNeighbouringExtractsIsReadOnce() throws IOException {
        Path one = extract("one", new long[] {1}, NAME, MILANO, PLACE, CITY, 0);
        Path other = extract("other", new long[] {1, 2}, NAME, MILANO, PLACE, CITY, 0, NAME, MONZA, PLACE, TOWN, 0);

        assertThat(StationNameSources.read(List.of(one, other))).extracting(NamedNode::name)
                .containsExactly("Milano", "Monza");
    }

    @Test
    void theDataIsBuiltAgainForAnotherLanguageOrATitleCacheThatChangedButNotFromTheSame() throws Exception {
        // Without a Wikidata item, so no title is fetched
        String extract = extract("italy", new long[] {1}, NAME, MONZA, PLACE, TOWN, 0).toString();
        Path titles = tempDir.resolve("titles.json"), data = tempDir.resolve("station-names.json");
        StationNameSources.main(new String[] {titles.toString(), data.toString(), "de,en", extract});
        FileTime built = FileTime.from(Instant.EPOCH);
        Files.setLastModifiedTime(data, built);

        StationNameSources.main(new String[] {titles.toString(), data.toString(), "de,en", extract});
        assertThat(Files.getLastModifiedTime(data)).isEqualTo(built);

        StationNameSources.main(new String[] {titles.toString(), data.toString(), "de,en,fr", extract});
        assertThat(Files.getLastModifiedTime(data)).isNotEqualTo(built);

        Files.setLastModifiedTime(data, built);
        Files.writeString(titles, "{\"entries\":{}}");
        StationNameSources.main(new String[] {titles.toString(), data.toString(), "de,en,fr", extract});
        assertThat(Files.getLastModifiedTime(data)).isNotEqualTo(built);
    }

    @Test
    void theTitlesAreFreshUntilTheOldestOfThemIsDue() {
        WikipediaTitles titles = new WikipediaTitles();
        LocalDate first = LocalDate.of(2026, 12, 2), second = LocalDate.of(2026, 12, 9);
        titles.put("Q42", first, LANGUAGES, Map.of());
        titles.put("Q490", second, LANGUAGES, Map.of());

        LocalDate freshUntil = titles.freshUntil(List.of("Q42", "Q490"));

        assertThat(titles.due(List.of("Q42", "Q490"), LANGUAGES, freshUntil)).isEmpty();
        assertThat(titles.due(List.of("Q42", "Q490"), LANGUAGES, freshUntil.plusDays(1))).containsExactly("Q42");
    }

    @Test
    void onlyCitiesAndTownsAskForWikipediaTitles() throws IOException {
        Path extract = extract("italy", new long[] {1, 2, 3, 4, 5},
                NAME, MONZA, PLACE, TOWN, WIKIDATA, Q42, 0,
                NAME, MILANO, PLACE, CITY, WIKIDATA, Q490, 0,
                NAME, MILANO, PLACE, CITY, WIKIDATA, Q490, 0,
                NAME, LECCO, PLACE, VILLAGE, WIKIDATA, Q42, 0,
                NAME, CENTRALE, RAILWAY, STATION, WIKIDATA, Q42, 0);
        List<NamedNode> nodes = StationNameSources.read(List.of(extract));

        assertThat(StationNameSources.titledWikidataIds(nodes)).containsExactly("Q42", "Q490");
        assertThat(StationNameSources.titledWikidataIds(nodes.subList(3, 5))).isEmpty();
    }

    @Test
    void theDataHoldsTheTitlesThatDifferAndOsmConfirmsAndTheLatinNamesOfNonLatinStations() {
        WikipediaTitles titles = new WikipediaTitles();
        LocalDate today = LocalDate.of(2026, 12, 9);
        titles.put("Q490", today, LANGUAGES, Map.of("de", "Mailand", "en", "Milan"));
        titles.put("Q3936", today, LANGUAGES, Map.of("de", "Neuenburg NE", "en", "Neuchâtel"));
        // Linked to its neighbour's item, whose title OSM does not know for this place
        titles.put("Q502", today, LANGUAGES, Map.of("de", "Oberstetten"));
        titles.put("Q42", today, LANGUAGES, Map.of("de", "Monza", "en", "Monza"));
        // Part of the bilingual name, and the name told apart from others: neither is another name
        titles.put("Q660", today, LANGUAGES, Map.of("de", "Bleiburg"));
        titles.put("Q661", today, LANGUAGES, Map.of("de", "Feldkirchen in Kärnten"));
        List<NamedNode> nodes = List.of(
                node(Kind.CITY, "Milano", Map.of("de", "Mailand", "en", "Milan", "la", "Mediolanum"), "Q490"),
                node(Kind.TOWN, "Neuchâtel", Map.of("de", "Neuenburg"), "Q3936"),
                node(Kind.TOWN, "Niederstetten", Map.of(), "Q502"),
                node(Kind.TOWN, "Monza", Map.of(), "Q42"),
                node(Kind.TOWN, "Bleiburg/Pliberk", Map.of("de", "Bleiburg"), "Q660"),
                node(Kind.TOWN, "Feldkirchen", Map.of("de", "Feldkirchen in Kärnten"), "Q661"),
                node(Kind.VILLAGE, "Lecco", Map.of("de", "Leck"), "Q490"),
                node(Kind.STATION, "北京南", Map.of("en", "Beijing South", "de", "北京南站"), null),
                // No Latin name in German: English for it; none in any language: pinyin for both
                node(Kind.STATION, "富海", Map.of("en", "Fuhai"), null),
                node(Kind.STATION, "东莞", Map.of("zh-Latn-pinyin", "Dōngguǎn", "zh_pinyin", "Dongguan"), null),
                node(Kind.STATION, "某站", Map.of("ja", "某駅"), null),
                // Romanized instead, by its country's system
                node(Kind.STATION, "София", Map.of("en", "Sofia"), null),
                node(Kind.STATION, "Milano Centrale", Map.of("en", "Milan Central"), null));

        StationNameData data = StationNameSources.data(nodes, titles, LANGUAGES);

        assertThat(data.languages()).isEqualTo(LANGUAGES);
        assertThat(data.places()).extracting(StationNameData.Place::name, StationNameData.Place::city,
                StationNameData.Place::names).containsExactly(
                tuple("Milano", true, Map.of("de", "Mailand", "en", "Milan")),
                tuple("Neuchâtel", false, Map.of("de", "Neuenburg")));
        assertThat(data.stations()).extracting(StationNameData.OsmStation::names)
                .containsExactly(Map.of("de", "Beijing South", "en", "Beijing South"),
                        Map.of("de", "Fuhai", "en", "Fuhai"), Map.of("de", "Dōngguǎn", "en", "Dōngguǎn"));
        assertThat(data.places().getFirst().latitude()).isEqualTo(45.0);
    }

    @Test
    void theDataFileIsReadBackAsWritten() throws IOException {
        StationNameData data = new StationNameData(LANGUAGES,
                List.of(new StationNameData.Place("Wien", 48.2, 16.37, true, Map.of("en", "Vienna"))),
                List.of(new StationNameData.OsmStation(42.7, 23.3, Map.of("en", "Sofia"))));
        Path file = tempDir.resolve("station-names.json");

        data.write(file);

        assertThat(StationNameData.read(file)).isEqualTo(data);
    }

    private static NamedNode node(Kind kind, String name, Map<String, String> names, String wikidataId) {
        return new NamedNode(kind, 450_000_000, 90_000_000, name, names, Optional.ofNullable(wikidataId));
    }

    /** One block of dense nodes with these IDs, node n at 45.0000000 + n·1e-7°, keysVals as the format holds them. */
    private Path extract(String name, long[] ids, int... keysVals) throws IOException {
        long[] latsE7 = new long[ids.length];
        long[] lonsE7 = new long[ids.length];
        for (int i = 0; i < ids.length; i++) {
            latsE7[i] = 450_000_000 + ids[i];
            lonsE7[i] = 90_000_000 + ids[i];
        }
        return OsmPbfTestFiles.write(tempDir.resolve(name + ".names.osm.pbf"), zlibBlob(HEADER_BLOB, new byte[0]),
                zlibBlob(DATA_BLOB, block(STRINGS, dense(ids, latsE7, lonsE7, keysVals))));
    }
}

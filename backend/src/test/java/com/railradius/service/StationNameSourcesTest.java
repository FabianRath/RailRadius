package com.railradius.service;

import com.railradius.service.StationNameSources.Kind;
import com.railradius.service.StationNameSources.NamedNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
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

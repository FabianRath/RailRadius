package com.railradius.service;

import com.railradius.model.Station;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class StationDisplayNamesTest {

    private static final double LAT = 48.0;
    private static final double LON = 11.0;

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            germany | S Südkreuz Bhf (Berlin)          | Berlin Südkreuz
            germany | S+U Berlin Hauptbahnhof          | Berlin Hauptbahnhof
            germany | Walldürn, Bahnhof                | Walldürn
            germany | Auerbach, oberer Bahnhof         | Auerbach, oberer Bahnhof
            germany | Annaberg-Buchholz, Unterer Bahnhof | Annaberg-Buchholz Unterer Bahnhof
            germany | Köln Porz Bf Porz                | Köln Porz
            germany | Grüna, Hp Grüna                  | Grüna
            germany | Neukirchen, Bf Neukirchen-Klaffenbach | Neukirchen-Klaffenbach
            germany | Bad Neuenahr-Ahrweiler Ahrweiler Bahnhof | Bad Neuenahr-Ahrweiler
            germany | Erkrath Erkrath S                | Erkrath
            germany | Schwerin Hbf Gl. 4b              | Schwerin Hbf
            germany | Potsdam Hauptbahnhof             | Potsdam Hauptbahnhof
            germany | Bahnhof                          | Bahnhof
            austria | Brunico, Stazione di Brunico     | Brunico
            germany | Aachen, Eilendorf Bf             | Aachen Eilendorf
            germany | KA Karlstor                      | Karlsruhe Karlstor
            denmark | Roskilde St.                     | Roskilde
            romania | Avrig Hm.                        | Avrig
            amtrak  | Bakersfield, CA Amtrak Station   | Bakersfield
            marc    | DUFFIELDS W VA MARC eb           | DUFFIELDS W VA
            france  | Paris Est                        | Paris Est
            france  | Paris Bercy Bourg. Pays d'Auv.   | Paris Bercy Bourgogne - Pays d'Auvergne
            france-idf | Luxembourg                    | Paris Luxembourg
            """)
    void aFeedsAdditionsAreNotShown(String source, String name, String shown) {
        assertThat(new StationNameRules().apply(source, name)).isEqualTo(shown);
    }

    @Test
    void theFeedOfTheStationsCountryNamesIt() {
        RailNetwork network = network(station("foreign:1", "Chalupki", "PL"), station("home:1", "Chałupki", "PL"),
                station("home:2", "Opole", "PL"), station("foreign:2", "Praha", "CZ"),
                station("foreign:3", "Brno", "CZ"));
        network.mergeStations(Map.of("home:1", "foreign:1"));

        assertThat(new StationDisplayNames().of(network, List.copyOf(network.stations()))).containsExactly(Map.entry("foreign:1", "Chałupki"));
        assertThat(network.getStation("foreign:1").getName()).isEqualTo("Chalupki");
    }

    @Test
    void stationsThatWouldShareANameKeepTheirOwn() {
        RailNetwork network = network(station("denmark:1", "Ry St.", "DK"), station("denmark:2", "Ry", "DK"));

        assertThat(new StationDisplayNames().of(network, List.copyOf(network.stations()))).isEmpty();
    }

    @Test
    void aShownNameIsServedAndBothNamesFindTheStation(@TempDir Path tempDir) throws IOException {
        BinaryCacheStore.BinaryCacheData data = GtfsTestFixtures.network(tempDir, "alpha").servedData(0);
        TransitGraph graph = new TransitGraph();
        graph.serve(data.withDisplayNames(Map.of("alpha:A1", "Alphastadt-Mitte")));
        StationSearchIndex index = new StationSearchIndex(graph);

        assertThat(graph.getStation("alpha:A1").getName()).isEqualTo("Alphastadt-Mitte");
        for (String query : List.of("Alphastadt-Mitte", "alphastadt mitte", "Alpha Central")) {
            assertThat(index.search(query, 5, NetworkMode.THEORETICAL)).extracting(Station::getId)
                    .contains("alpha:A1");
        }
        assertThat(data.stations()).filteredOn(station -> station.getId().equals("alpha:A1"))
                .extracting(Station::getName).containsExactly("Alpha Central");
    }

    private static RailNetwork network(Station... stations) {
        RailNetwork network = new RailNetwork();
        for (Station station : stations) network.addStationIfAbsent(station);
        return network;
    }

    private static Station station(String id, String name, String country) {
        return Station.builder().id(id).name(name).latitude(LAT).longitude(LON).country(country).build();
    }
}

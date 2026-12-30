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
            austria | Tullnerfeld Bahnhof              | Tullnerfeld
            germany | Basel Bad Bf                     | Basel Bad Bf
            germany | Auerbach, oberer Bahnhof         | Auerbach, oberer Bahnhof
            germany | Annaberg-Buchholz, Unterer Bahnhof | Annaberg-Buchholz Unterer Bahnhof
            germany | Köln Porz Bf Porz                | Köln Porz
            germany | Grüna, Hp Grüna                  | Grüna
            germany | Neukirchen, Bf Neukirchen-Klaffenbach | Neukirchen-Klaffenbach
            germany | Bad Neuenahr-Ahrweiler Ahrweiler Bahnhof | Bad Neuenahr-Ahrweiler Ahrweiler
            germany | Offenbach (Main)-Bieber Bieber Bahnhof | Offenbach (Main)-Bieber
            germany | Delitzsch unt Bf                 | Delitzsch unt Bf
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
            japan   | Jr淡路                             | JR淡路
            malaysia | Kl Sentral                        | KL Sentral
            malaysia | Jb Sentral                        | JB Sentral
            malaysia | Ukm                               | UKM
            dart    | Dfw North Station                  | DFW North
            dart    | Ut Dallas Station                  | UT Dallas
            dart    | Ebj Union Station                  | EBJ Union
            dart    | Mlk Station                        | MLK
            dart    | Lbj / Central Station              | LBJ / Central
            dart    | Smu/Mockingbird Station            | SMU/Mockingbird
            dart    | Unt Dallas Station                 | UNT Dallas
            dart    | Va Medical Center Station          | VA Medical Center
            dart    | Illinois Tc/Station                | Illinois TC/Station
            malaysia | Woodlands Ciq                     | Woodlands CIQ
            """)
    void aFeedsAdditionsAreNotShown(String source, String name, String shown) {
        assertThat(new StationNameRules().apply(source, name)).isEqualTo(shown);
    }

    @Test
    void aNameOfWhichTheRulesLeaveNoWordIsShownAsItIs() {
        assertThat(new StationNameRules().apply("germany", "A Bahnhof")).isEqualTo("A Bahnhof");
    }

    @Test
    void theFeedOfTheStationsCountryNamesIt() {
        RailNetwork network = network(station("foreign:1", "Chalupki", "PL"), station("home:1", "Chałupki", "PL"),
                station("home:2", "Opole", "PL"), station("foreign:2", "Praha", "CZ"),
                station("foreign:3", "Brno", "CZ"));
        network.mergeStations(Map.of("home:1", "foreign:1"));

        assertThat(shown(network)).containsExactly(Map.entry("foreign:1", "Chałupki"));
        assertThat(network.getStation("foreign:1").getName()).isEqualTo("Chalupki");
    }

    // A feed of the country in another language, in capitals, with other words, or with nothing more to say
    @ParameterizedTest
    @CsvSource({"Antwerpen-Centraal, Anvers-Central", "Figueres-Vilafant, FIGUERES-VILAFANT",
            "Copenhagen Airport, CPH Lufthavn", "Hamburg-Langenfelde, Langenfelde", "Empel-Rees, Rees Empel",
            "Chałupki, Nowe Chalupki", "Triangeln, MALMÖ TRIANGELN", "Triangeln, Triangeln Malmö"})
    void anotherNameThatLosesSomethingIsNotShown(String own, String ofTheCountrysFeed) {
        RailNetwork network = network(station("foreign:1", own, "PL"), station("home:1", ofTheCountrysFeed, "PL"),
                station("home:2", "Opole", "PL"), station("foreign:2", "Praha", "CZ"),
                station("foreign:3", "Brno", "CZ"));
        network.mergeStations(Map.of("home:1", "foreign:1"));

        assertThat(shown(network)).isEmpty();
    }

    @Test
    void theTownIsShownWhereOneOfTheStopsNamesIt() {
        RailNetwork network = network(station("germany:1", "Langenfelde", "DE"),
                station("germany:2", "Hamburg-Langenfelde Bahnhof", "DE"));
        network.mergeStations(Map.of("germany:2", "germany:1"));

        assertThat(shown(network)).containsExactly(Map.entry("germany:1", "Hamburg-Langenfelde"));
    }

    @Test
    void aStopMergedIntoAStopThatWasMergedStillNamesTheStation() {
        RailNetwork network = network(station("home:1", "Langenfelde", "DE"), station("home:2", "Langenfelde", "DE"),
                station("home:3", "Hamburg-Langenfelde", "DE"));
        network.mergeStations(Map.of("home:3", "home:2", "home:2", "home:1"));

        assertThat(shown(network)).containsExactly(Map.entry("home:1", "Hamburg-Langenfelde"));
    }

    // So that one load after another shows the same name, in whatever order the stops were merged
    @Test
    void ofTwoStopsThatNameTheTownTheFirstByIdNamesTheStation() {
        RailNetwork network = network(station("home:1", "Langenfelde", "DE"),
                station("home:2", "Hamburg Langenfelde", "DE"), station("home:3", "Altona Langenfelde", "DE"));
        network.mergeStations(Map.of("home:3", "home:1", "home:2", "home:1"));

        assertThat(shown(network)).containsExactly(Map.entry("home:1", "Hamburg Langenfelde"));
    }

    // 0.1° of latitude is 11 km, 0.5° 56 km
    @ParameterizedTest
    @CsvSource({"0, 0", "0.1, 0", "0.5, 1"})
    void onlyStationsNearEachOtherMustKeepTwoNames(double degreesApart, int renamed) {
        Station other = station("denmark:2", "Ry", "DK");
        other.setLatitude(LAT + degreesApart);
        RailNetwork network = network(station("denmark:1", "Ry St.", "DK"), other);

        assertThat(shown(network)).hasSize(renamed);
    }

    // The other feed's home is Czechia, so it says nothing about how a German station is called
    @Test
    void aFeedOfAnotherCountryDoesNotNameAStation() {
        RailNetwork network = network(station("home:1", "Langenfelde", "DE"), station("home:2", "Ulm", "DE"),
                station("foreign:1", "Hamburg-Langenfelde", "DE"), station("foreign:2", "Praha", "CZ"),
                station("foreign:3", "Brno", "CZ"));
        network.mergeStations(Map.of("foreign:1", "home:1"));

        assertThat(shown(network)).isEmpty();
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

    @Test
    void aRenamedStationIsStillFoundByItsTranslatedName(@TempDir Path tempDir) throws IOException {
        TransitGraph graph = new TransitGraph();
        graph.serve(GtfsTestFixtures.network(tempDir, "omega").servedData(0)
                .withDisplayNames(Map.of("omega:O1", "Köln")));

        assertThat(new StationSearchIndex(graph).search("Cologne Main Station", 5, NetworkMode.THEORETICAL))
                .extracting(Station::getId).contains("omega:O1");
    }

    // Stuttgart is "Hauptbahnhof" in its own feed; foreign feeds name the town
    @Test
    void aNameThatSaysNoPlaceGivesWayToAnyFeedsNameWithTheTown() {
        RailNetwork network = network(station("home:1", "Hauptbahnhof", "DE"), station("home:2", "Ulm", "DE"),
                station("foreign:1", "Stuttgart Hauptbahnhof", "DE"), station("foreign:2", "Praha", "CZ"),
                station("foreign:3", "Brno", "CZ"));
        network.mergeStations(Map.of("foreign:1", "home:1"));

        assertThat(shown(network)).containsExactly(Map.entry("home:1", "Stuttgart Hauptbahnhof"));
    }

    @Test
    void aDirectionThatSaysNoPlaceIsLeftToTheLastStation() {
        assertThat(headsignOf("Hauptbahnhof")).isNull();
        assertThat(headsignOf("Hauptbahnhof (tief)")).isNull();
        assertThat(headsignOf("Ostbahnhof")).isNull();
        assertThat(headsignOf("Westbahnhof")).isNull();
        assertThat(headsignOf("Ulm Hauptbahnhof")).isEqualTo("Ulm Hauptbahnhof");
        assertThat(headsignOf("Grand Central")).isEqualTo("Grand Central");
    }

    private static String headsignOf(String feedsHeadsign) {
        return RailTripReader.tripInfo("germany", "280", null,
                RailTripReader.shownHeadsign("germany", feedsHeadsign),
                new RailTripReader.RailRoute("IC", null, null, null, null, null),
                StationNameVariants::isOnlyAStationWord).headsign();
    }

    private static Map<String, String> shown(RailNetwork network) {
        return new StationDisplayNames().of(network, List.copyOf(network.stations()));
    }

    private static RailNetwork network(Station... stations) {
        return TestNetwork.of(stations).built();
    }

    private static Station station(String id, String name, String country) {
        return Station.builder().id(id).name(name).latitude(LAT).longitude(LON).country(country).build();
    }
}

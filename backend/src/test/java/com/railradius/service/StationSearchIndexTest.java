package com.railradius.service;

import com.railradius.model.Station;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StationSearchIndexTest {

    @TempDir
    static Path tempDir;

    static StationSearchIndex index;
    private static StationSearchIndex omegaIndex;

    @BeforeAll
    static void buildIndex() throws Exception {
        index = new StationSearchIndex(GtfsTestFixtures.load(tempDir, "alpha", "beta"));
        omegaIndex = new StationSearchIndex(GtfsTestFixtures.load(tempDir.resolve("omega"), "omega"));
    }

    @Test
    void searchMatchesAnyPartOfTheNameIgnoringCase() {
        assertThat(ids(index.search("NORTH", 10, NetworkMode.LIVE))).containsExactly("alpha:A2");
        assertThat(ids(index.search("town st", 10, NetworkMode.LIVE))).containsExactly("beta:B1");
    }

    @Test
    void queriesShorterThanATrigramStillMatch() {
        assertThat(ids(index.search("al", 10, NetworkMode.LIVE)))
                .containsExactlyInAnyOrder("alpha:A1", "alpha:A2", "alpha:A4");
    }

    @Test
    void queryWithAnUnknownTrigramFindsNothing() {
        assertThat(index.search("alpha xyz", 10, NetworkMode.LIVE)).isEmpty();
    }

    @Test
    void stationsWithoutOutgoingEdgesAreNotFound() {
        assertThat(index.search("Beta City", 10, NetworkMode.LIVE)).isEmpty();
    }

    @Test
    void searchReturnsAtMostTheLimit() {
        assertThat(index.search("alpha", 2, NetworkMode.LIVE)).hasSize(2);
    }

    @Test
    void limitOutsideTheApiBoundsIsRejected() {
        assertThatThrownBy(() -> index.search("alpha", 0, NetworkMode.LIVE))
                .isInstanceOf(SearchRefusal.class);
        assertThatThrownBy(() -> index.search("alpha", -1, NetworkMode.LIVE))
                .isInstanceOf(SearchRefusal.class);
        assertThatThrownBy(() -> index.search("", StationSearchIndex.MAX_LIMIT + 1, NetworkMode.LIVE))
                .isInstanceOf(SearchRefusal.class);
        assertThat(index.search("alpha", StationSearchIndex.MAX_LIMIT, NetworkMode.LIVE)).isNotEmpty();
    }

    @Test
    void queryLongerThanTheMaximumIsRejected() {
        String longest = "a".repeat(StationSearchIndex.MAX_QUERY_LENGTH);
        assertThat(index.search(longest, 10, NetworkMode.LIVE)).isEmpty();
        assertThatThrownBy(() -> index.search(longest + "a", 10, NetworkMode.LIVE))
                .isInstanceOf(SearchRefusal.class);
    }

    @Test
    void aLoadServesTheIndexOfItsStations(@TempDir Path dir) throws Exception {
        TransitGraph graph = new TransitGraph();
        StationSearchIndex loadedIndex = new StationSearchIndex(graph);

        GtfsTestFixtures.dataService(dir, graph, "alpha", "beta").loadFromFiles();

        assertThat(ids(loadedIndex.search("central", 10, NetworkMode.LIVE))).containsExactly("alpha:A1");
    }

    @Test
    void searchIgnoresAccentsAndFindsGermanSpellingAndTranslatedCityNames() {
        assertThat(ids(omegaIndex.search("koln", 10, NetworkMode.LIVE))).containsExactly("omega:O1");
        assertThat(ids(omegaIndex.search("Koeln Hbf", 10, NetworkMode.LIVE))).containsExactly("omega:O1");
        assertThat(ids(omegaIndex.search("cologne", 10, NetworkMode.LIVE))).containsExactly("omega:O1");
        assertThat(ids(omegaIndex.search("lodz", 10, NetworkMode.LIVE))).containsExactly("omega:O3");
        assertThat(omegaIndex.search("vienna", 10, NetworkMode.LIVE)).isEmpty();
    }

    @Test
    void searchFindsStationsByTheirTranslatedStopNames() {
        assertThat(ids(omegaIndex.search("main station", 10, NetworkMode.LIVE))).containsExactly("omega:O1");
        assertThat(ids(omegaIndex.search("factory", 10, NetworkMode.LIVE))).containsExactly("omega:O3");
        assertThat(omegaIndex.search("riverside", 10, NetworkMode.LIVE)).as("translates another field").isEmpty();
    }

    @Test
    void searchFindsAStationShownInEnglishByItsOwnName() {
        assertThat(ids(omegaIndex.search("skopje", 10, NetworkMode.LIVE))).containsExactly("omega:O4");
        assertThat(ids(omegaIndex.search("Скопје", 10, NetworkMode.LIVE))).containsExactly("omega:O4");
        assertThat(ids(omegaIndex.search("北京", 10, NetworkMode.LIVE))).containsExactly("omega:O5");
    }

    // #205
    @Test
    void searchFindsAStationWithoutLatinLettersByTheRomanizedNameThePageShows() {
        assertThat(ids(omegaIndex.search("beograd", 10, NetworkMode.LIVE))).containsExactly("omega:O6");
        assertThat(ids(omegaIndex.search("Београд", 10, NetworkMode.LIVE))).containsExactly("omega:O6");
    }

    // #78
    @Test
    void searchFindsAMergedStationByTheNameOfItsAlias(@TempDir Path dir) throws Exception {
        // kappa's K3 "Lambda Gate" is merged into lambda's L1 "Lambdastadt Ost"
        StationSearchIndex mergedIndex = new StationSearchIndex(GtfsTestFixtures.load(dir, "kappa", "lambda"));

        assertThat(ids(mergedIndex.search("lambda gate", 10, NetworkMode.LIVE))).containsExactly("lambda:L1");
    }

    @Test
    void searchFindsAMergedStationByTheTranslatedNameOfItsAlias() {
        assertThat(ids(index.search("grenzstadt", 10, NetworkMode.LIVE))).containsExactly("beta:B1");
    }

    @Test
    void theWordsOfANameMayBeTypedInAnyOrder() {
        assertThat(ids(omegaIndex.search("hbf koeln", 10, NetworkMode.LIVE))).containsExactly("omega:O1");
    }

    // From Saturday 28 March no train leaves Zeta Junction: ZT9 runs on weekdays up to 27 March (#211)
    @Test
    void stationWhoseDeparturesAreAllPastIsNotFound(@TempDir Path dir) throws Exception {
        StationSearchIndex everyDay = new StationSearchIndex(GtfsTestFixtures.load(dir.resolve("every-day"), "zeta"));
        StationSearchIndex lastWeekend = new StationSearchIndex(
                GtfsTestFixtures.load(dir.resolve("last-weekend"), LocalDate.of(2026, 3, 28), "zeta"));

        assertThat(ids(everyDay.search("junction", 10, NetworkMode.LIVE))).containsExactly("zeta:Z7");
        assertThat(lastWeekend.search("junction", 10, NetworkMode.LIVE)).isEmpty();
    }

    // The page's suggestions: the big station comes before the halts that share its name, whatever their IDs
    @Test
    void stationsWithMoreNextStationsComeFirst() {
        assertThat(ids(lakeIndex().search("lake", 10, NetworkMode.LIVE))).containsExactly("x:B", "x:A");
    }

    @Test
    void aHyphenInANameOrAQueryCountsAsASpace() {
        StationSearchIndex lake = lakeIndex();

        assertThat(ids(lake.search("lake town", 10, NetworkMode.LIVE))).containsExactly("x:B");
        assertThat(ids(lake.search("lake-halt", 10, NetworkMode.LIVE))).containsExactly("x:A");
    }

    // #399: what visitors type, and the station's name in the full data
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Frankfurt Hbf          | Frankfurt (Main) Hauptbahnhof
            Zürich Hbf             | Zürich HB
            Zürich Hauptbahnhof    | Zürich HB
            Freiburg Hbf           | Freiburg Hauptbahnhof
            Dortmund Hauptbahnhof  | Dortmund Hbf
            Berlin Friedrichstraße | S+U Friedrichstr. Bhf (Berlin)
            Berlin Friedrichstrass | S+U Friedrichstr. Bhf (Berlin)
            Sankt Gallen           | St. Gallen
            Saint Malo             | St-Malo
            St Pölten              | Sankt Pölten Hbf
            Hamburg Altona         | Hamburg-Altona
            Kings Cross            | London King's Cross
            l'aquila               | L'Aquila
            aquila                 | L'Aquila
            """)
    void aStationIsFoundByTheNamePeopleUsuallyType(String typed, String name) {
        StationSearchIndex usual = indexOf("Frankfurt (Main) Südbahnhof", "Zürich Oerlikon", "Freiburg-Wiehre",
                "Dortmund-Hörde", "Berlin Friedrichshagen", "St. Margrethen", "Hamburg Hbf", "London Bridge",
                "Frankfurt (Main) Hauptbahnhof", "Zürich HB", "Freiburg Hauptbahnhof", "Dortmund Hbf",
                "S+U Friedrichstr. Bhf (Berlin)", "St. Gallen", "St-Malo", "Sankt Pölten Hbf", "Hamburg-Altona",
                "London King's Cross", "L'Aquila");

        assertThat(names(usual.search(typed, 5, NetworkMode.LIVE))).containsExactly(name);
    }

    // #399
    @Test
    void wholeWordsComeBeforeWordsThatOnlyBeginAsTypedAndThoseBeforeLettersInsideAWord() {
        StationSearchIndex towns = indexOf("Venice Mestre", "Nicetown", "Nice-Ville", "Nice Saint-Augustin");

        assertThat(names(towns.search("nice", 10, NetworkMode.LIVE)))
                .containsExactly("Nice-Ville", "Nice Saint-Augustin", "Nicetown", "Venice Mestre");
    }

    // #399: "ham" is on the way to Hamburg more often than it means West Ham
    @Test
    void aFarBetterConnectedStationThatBeginsAsTypedComesBeforeAWholeWord() {
        StationSearchIndex towns = indexOf("Hamburg Hbf", "Roma Termini", "Roma Tiburtina", "Romanshorn", "Hamm",
                "Brisbane (Roma Street)", "West Ham");

        assertThat(names(towns.search("ham", 10, NetworkMode.LIVE))).containsExactly("Hamburg Hbf", "West Ham", "Hamm");
        assertThat(names(towns.search("roma", 10, NetworkMode.LIVE)))
                .containsExactly("Roma Termini", "Roma Tiburtina", "Brisbane (Roma Street)", "Romanshorn");
    }

    // #399: feeds write the word for a station in many ways or leave it out
    @ParameterizedTest
    @ValueSource(strings = {"Luzern Hbf", "Luzern Bahnhof", "Gare de Luzern", "Luzern station"})
    void aWordForStationThatNoNameHasIsPassedOver(String typed) {
        StationSearchIndex towns = indexOf("Bern", "Luzern", "Luzern Verkehrshaus");

        assertThat(names(towns.search(typed, 10, NetworkMode.LIVE))).containsExactly("Luzern", "Luzern Verkehrshaus");
    }

    // #399
    @ParameterizedTest
    @ValueSource(strings = {"Salzbrg Hbf", "Salzzburg Hbf", "Salzburk Hbf", "Slazburg Hbf", "Zalzburg", "Salzbrug",
            "Salzbuk", "Salzburg Hbd"})
    void oneTypingErrorInAWordStillFindsTheStation(String typed) {
        StationSearchIndex towns = indexOf("Wien Hbf", "Salzburg Hbf", "Augsburg Hbf");

        assertThat(names(towns.search(typed, 10, NetworkMode.LIVE))).containsExactly("Salzburg Hbf");
    }

    // #399
    @Test
    void typingErrorsAreOnlyLookedForWhereNoWordBeginsAsTyped() {
        StationSearchIndex towns = indexOf("Bergen", "Berlin Hbf", "Bernau", "Berlingen");

        assertThat(names(towns.search("berlin", 10, NetworkMode.LIVE))).containsExactly("Berlin Hbf", "Berlingen");
        assertThat(names(towns.search("bernin", 10, NetworkMode.LIVE))).containsExactly("Berlin Hbf");
        assertThat(towns.search("bxr", 10, NetworkMode.LIVE)).as("too short to tell an error").isEmpty();
        assertThat(towns.search("bexxin", 10, NetworkMode.LIVE)).as("two errors").isEmpty();
    }

    @Test
    void aTextWithoutLettersOrDigitsFindsNothing() {
        assertThat(index.search("--", 10, NetworkMode.LIVE)).isEmpty();
    }

    /** "Lake Halt" (x:A) has one next station, "Lake-Town" (x:B) two. */
    private static StationSearchIndex lakeIndex() {
        TestNetwork network = TestNetwork.of(
                Station.builder().id("x:A").name("Lake Halt").latitude(50.0).longitude(10.0).build(),
                Station.builder().id("x:B").name("Lake-Town").latitude(51.0).longitude(10.0).build(),
                Station.builder().id("x:C").name("Far End").latitude(52.0).longitude(10.0).build(),
                Station.builder().id("x:D").name("Side End").latitude(53.0).longitude(10.0).build());
        TripInfo info = new TripInfo(null, null, null);
        network.addTrip("T1", List.of("x:A", "x:B", "x:C"), info, "S", DataQuality.EXACT);
        network.addLeg("T1", "x:A", "x:B", 1000, 1600);
        network.addLeg("T1", "x:B", "x:C", 2000, 2600);
        network.addTrip("T2", List.of("x:B", "x:D"), info, "S", DataQuality.EXACT);
        network.addLeg("T2", "x:B", "x:D", 3000, 3600);
        return served(network);
    }

    /** Stations with these names, the best connected first. */
    private static StationSearchIndex indexOf(String... names) {
        TestNetwork network = TestNetwork.of();
        TripInfo info = new TripInfo(null, null, null);
        for (int i = 0; i < names.length; i++) {
            String id = "x:" + i;
            network.addStationIfAbsent(
                    Station.builder().id(id).name(names[i]).latitude(50.0).longitude((double) i).build());
            for (int end = i; end < names.length; end++) {
                String trip = "T" + i + "-" + end;
                network.addTrip(trip, List.of(id, "end:" + end), info, "S", DataQuality.EXACT);
                network.addLeg(trip, id, "end:" + end, 1000, 1600);
            }
        }
        return served(network);
    }

    private static StationSearchIndex served(TestNetwork network) {
        TransitGraph graph = TransitGraph.withToday(GtfsTestFixtures.TODAY);
        graph.serve(network.built().servedData(graph.todayEpochDay()));
        return new StationSearchIndex(graph);
    }

    private static List<String> names(List<Station> stations) {
        return stations.stream().map(Station::getName).toList();
    }

    private static List<String> ids(List<Station> stations) {
        return stations.stream().map(Station::getId).toList();
    }
}

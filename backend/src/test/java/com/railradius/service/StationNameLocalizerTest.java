package com.railradius.service;

import com.railradius.model.Station;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class StationNameLocalizerTest {

    private static final List<String> LANGUAGES = List.of("de", "en");
    // About 1 km, well within a city's or town's reach
    private static final double NEARBY_DEG = 0.01;

    @TempDir
    Path tempDir;

    @Test
    void omegaStationsGetTheirCityInTheLanguageAndLatinLettersAlways() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "omega");
        StationNameLocalizer localizer = new StationNameLocalizer(new StationNameData(LANGUAGES, List.of(
                city("Köln", 60.0, 40.0, Map.of("en", "Cologne")),
                // Only a word of "Wiener Neustadt Hbf", never replaced
                city("Wien", 60.5, 40.5, Map.of("en", "Vienna")),
                city("Београд", 63.0, 43.0, Map.of("en", "Belgrade", "de", "Belgrad"))), List.of()));

        Map<String, String> english = localizer.names(graph.getAllStations().values(), "en");

        // Скопје is "Skopje" already, from the feed's translations.txt; 北京南 has no romanization here
        assertThat(english).isEqualTo(Map.of("omega:O1", "Cologne Hbf", "omega:O6", "Belgrade tsentar"));
        assertThat(localizer.names(graph.getAllStations().values(), "de"))
                .isEqualTo(Map.of("omega:O6", "Belgrad tsentar"));
    }

    @Test
    void withoutNameDataNamesAreOnlyRomanized() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "omega");
        StationNameLocalizer localizer = new StationNameLocalizer(StationNameData.EMPTY);

        assertThat(localizer.languages()).isEmpty();
        assertThat(localizer.names(graph.getAllStations().values(), "en"))
                .isEqualTo(Map.of("omega:O6", "Beograd tsentar"));
    }

    // The served answers are built from it after the start, so it must not fail them
    @Test
    void aFileWithoutOneOfItsFieldsCountsAsUnreadable() throws IOException {
        Path file = Files.writeString(tempDir.resolve("station-names.json"),
                "{\"languages\": [\"de\", \"en\"], \"stations\": []}");

        assertThat(StationNameLocalizer.read(file).languages()).isEmpty();
    }

    @Test
    void aNearbyOsmStationsNameInTheLanguageNamesOnlyWhatCannotBeRomanized() {
        StationNameLocalizer localizer = new StationNameLocalizer(new StationNameData(LANGUAGES, List.of(),
                List.of(new StationNameData.OsmStation(39.8650, 116.3785, Map.of("en", "Beijing South")),
                        new StationNameData.OsmStation(39.9, 116.3785, Map.of("en", "Too Far")),
                        new StationNameData.OsmStation(45.8277, 19.6339, Map.of("en", "Backa Topola")))));

        assertThat(localizer.localized(station("北京南", 39.8651, 116.3785, "CN"), "en")).isEqualTo("Beijing South");
        assertThat(localizer.localized(station("北京南", 39.8651, 116.3785, "CN"), "de")).isEqualTo("北京南");
        assertThat(localizer.localized(station("Бачка Топола", 45.8277, 19.6339, "RS"), "en"))
                .isEqualTo("Bačka Topola");
    }

    @Test
    void theLongestNearbyPlaceNameIsReplacedUnlessTheNameHasTheTranslationAlready() {
        StationNameLocalizer localizer = new StationNameLocalizer(new StationNameData(LANGUAGES, List.of(
                town("Frankfurt", 50.1, 8.7, Map.of("en", "Frankfort")),
                city("Frankfurt am Main", 50.1, 8.7, Map.of("en", "Frankfurt")),
                town("Sierre", 46.29, 7.53, Map.of("de", "Siders"))), List.of()));

        assertThat(localizer.localized(station("Frankfurt am Main Hbf", 50.1, 8.7, "DE"), "en"))
                .isEqualTo("Frankfurt Hbf");
        assertThat(localizer.localized(station("Sierre/Siders", 46.29, 7.53, "CH"), "de")).isEqualTo("Sierre/Siders");
        assertThat(localizer.localized(station("Sierre", 46.29, 7.53, "CH"), "de")).isEqualTo("Siders");
    }

    @Test
    void aPlaceNamesOnlyStationsWithinItsReach() {
        StationNameLocalizer localizer = new StationNameLocalizer(new StationNameData(LANGUAGES, List.of(
                city("Wien", 48.2, 16.37, Map.of("en", "Vienna")),
                town("Baden", 48.0, 16.23, Map.of("en", "Baden near Vienna"))), List.of()));

        // 15 km from the city node, 30 km from the town's
        assertThat(localizer.localized(station("Wien Hütteldorf", 48.2 + 0.135, 16.37, "AT"), "en"))
                .isEqualTo("Vienna Hütteldorf");
        assertThat(localizer.localized(station("Baden Ost", 48.27, 16.23, "AT"), "en")).isEqualTo("Baden Ost");
        assertThat(localizer.localized(station("Baden", 48.0 + NEARBY_DEG, 16.23, "AT"), "en"))
                .isEqualTo("Baden near Vienna");
    }

    private static StationNameData.Place city(String name, double latitude, double longitude,
                                              Map<String, String> names) {
        return new StationNameData.Place(name, latitude, longitude, true, names);
    }

    private static StationNameData.Place town(String name, double latitude, double longitude,
                                              Map<String, String> names) {
        return new StationNameData.Place(name, latitude, longitude, false, names);
    }

    private static Station station(String name, double latitude, double longitude, String country) {
        return Station.builder().id("test:" + name).name(name).latitude(latitude).longitude(longitude)
                .country(country).build();
    }
}

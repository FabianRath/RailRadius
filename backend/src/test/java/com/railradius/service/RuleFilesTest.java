package com.railradius.service;

import com.railradius.util.ResourceLines;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Reads the app's own rule files with the classes that read them at a load. Several have a namesake in the test
 * resources, which hides them from every other test: a line listed twice would only fail the next load of the zips.
 */
class RuleFilesTest {

    private static final Map<String, Class<?>> READERS = Map.ofEntries(
            Map.entry("change-times.txt", ChangeTimeRules.class),
            Map.entry("cities.txt", CityRules.class),
            Map.entry("feed-quality.txt", FeedQualities.class),
            Map.entry("home-countries.txt", HomeCountries.class),
            Map.entry("not-rail.txt", NotRailRules.class),
            Map.entry("operator-short-names.txt", JoinedTrainInfo.class),
            Map.entry("placeholder-trips.txt", PlaceholderTrips.class),
            Map.entry("refresh-starts.txt", RefreshStarts.class),
            Map.entry("regions.txt", NetworkRegions.class),
            Map.entry("route-types.txt", RouteTypes.class),
            Map.entry("station-aliases.txt", StationNameVariants.class),
            Map.entry("station-codes.txt", StationCodes.class),
            Map.entry("station-name-rules.txt", StationNameRules.class),
            Map.entry("station-overrides.txt", StationOverrides.class),
            Map.entry("through-places.txt", ThroughPlaces.class),
            Map.entry("train-categories.txt", TrainCategories.class),
            Map.entry("train-category-columns.txt", TrainCategories.class),
            Map.entry("train-name-rules.txt", TrainNameRules.class),
            Map.entry("train-number-feeds.txt", TrainNumberFeeds.class),
            Map.entry("two-language-names.txt", TwoLanguageNames.class));

    @ParameterizedTest
    @MethodSource("readers")
    void theAppsRuleFileIsReadable(Class<?> reader) throws Exception {
        URL mainClasses = reader.getProtectionDomain().getCodeSource().getLocation();
        try (MainClassLoader loader = new MainClassLoader(mainClasses)) {
            Constructor<?> constructor = Class.forName(reader.getName(), true, loader).getDeclaredConstructor();
            constructor.setAccessible(true);

            assertThatCode(constructor::newInstance).as(reader.getSimpleName()).doesNotThrowAnyException();
        }
    }

    @Test
    void everyRuleFileHasItsReaderHere() throws IOException {
        try (Stream<Path> files = Files.list(Path.of("src/main/resources"))) {
            assertThat(files.map(file -> file.getFileName().toString()).filter(name -> name.endsWith(".txt")))
                    .containsExactlyInAnyOrderElementsOf(READERS.keySet());
        }
    }

    // Several readers keep the first or the last of two equal rules without a word
    @Test
    void noRuleFileHasALineTwice() {
        for (String file : READERS.keySet()) {
            Path path = Path.of("src/main/resources", file);
            assertThat(ResourceLines.read(path)).as(file).doesNotHaveDuplicates();
        }
    }

    private static Set<Class<?>> readers() {
        return READERS.values().stream().collect(Collectors.toSet());
    }

    /** Loads the app's classes and resources from its own folder only, so no test resource stands in for one. */
    private static final class MainClassLoader extends URLClassLoader {

        MainClassLoader(URL mainClasses) {
            super(new URL[] {mainClasses}, null);
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            return name.startsWith("com.railradius.") ? super.findClass(name)
                    : RuleFilesTest.class.getClassLoader().loadClass(name);
        }
    }
}

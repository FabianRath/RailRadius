package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class WikipediaTitlesTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 2);
    private static final List<String> EN_DE = List.of("en", "de");

    @TempDir
    Path tempDir;

    @Test
    void onlyUnknownStaleOrIncompleteEntriesAreDue() {
        WikipediaTitles titles = new WikipediaTitles();
        titles.put("Q1", TODAY, EN_DE, Map.of("en", "Milan", "de", "Mailand"));
        titles.put("Q2", TODAY.minus(WikipediaTitles.REFRESH_AFTER), EN_DE, Map.of());
        titles.put("Q3", TODAY.minus(WikipediaTitles.REFRESH_AFTER).minusDays(1), EN_DE, Map.of("en", "Monza"));
        titles.put("Q4", TODAY, List.of("en"), Map.of("en", "Lecco"));

        assertThat(titles.due(List.of("Q5", "Q4", "Q3", "Q2", "Q1"), EN_DE, TODAY)).containsExactly("Q3", "Q4", "Q5");
        assertThat(titles.due(List.of("Q4"), List.of("en"), TODAY)).isEmpty();
    }

    @Test
    void titlesSurviveTheCacheFile() throws IOException {
        Path file = tempDir.resolve("titles.json");
        WikipediaTitles titles = new WikipediaTitles();
        titles.put("Q490", TODAY, EN_DE, Map.of("en", "Milan", "de", "Mailand"));
        titles.put("Q42", TODAY, EN_DE, Map.of("en", "Monza"));

        titles.write(file);
        WikipediaTitles read = WikipediaTitles.read(file);

        assertThat(read.title("Q490", "de")).contains("Mailand");
        assertThat(read.title("Q42", "de")).isEmpty();
        assertThat(read.title("Q7", "en")).isEmpty();
        assertThat(read.due(List.of("Q490", "Q42"), EN_DE, TODAY)).isEmpty();
        assertThat(tempDir.resolve("titles.json.part")).doesNotExist();
    }

    @Test
    void aMissingCacheFileIsAnEmptyCache() throws IOException {
        WikipediaTitles titles = WikipediaTitles.read(tempDir.resolve("missing.json"));

        assertThat(titles.due(List.of("Q1"), EN_DE, TODAY)).containsExactly("Q1");
    }
}

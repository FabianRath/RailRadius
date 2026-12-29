package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;

class StopNameTranslationsTest {

    @TempDir
    Path tempDir;

    @Test
    void aCorrectedEnglishNameReplacesTheOneTheFeedGivesByName() throws IOException {
        Path zip = GtfsTestFixtures.zipOf(tempDir, Map.of("translations.txt",
                "table_name,field_name,language,translation,record_id,field_value\n"
                        + "stops,stop_name,en,Wrong Name,,Москва\n"));
        try (ZipFile zipFile = new ZipFile(zip.toFile())) {
            StopNameTranslations translations = StopNameTranslations.load(zipFile);

            translations.correctEnglish("S1", "Right Name");

            assertThat(translations.of("S1", "Москва")).containsExactly("Right Name");
            assertThat(translations.of("S2", "Москва")).containsExactly("Wrong Name");
        }
    }
}

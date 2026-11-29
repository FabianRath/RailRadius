package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Station names of feeds that write them in capitals (Trenitalia, TCDD, Ouigo). */
class StationNameCasingTest {

    private final StationNameCasing italian = StationNameCasing.forCapitalsFeed(Locale.ITALIAN);

    @TempDir
    Path tempDir;

    @Test
    void namesInCapitalsGetTitleCase() {
        assertThat(italian.apply("MILANO PORTA GARIBALDI")).isEqualTo("Milano Porta Garibaldi");
        assertThat(italian.apply("ZARAGOZA-DELICIAS")).isEqualTo("Zaragoza-Delicias");
        assertThat(italian.apply("ELCHE AV/ELX AV")).isEqualTo("Elche Av/Elx Av");
    }

    @Test
    void joiningWordsInsideANameStayLowerCase() {
        assertThat(italian.apply("REGGIO DI CALABRIA CENTRALE")).isEqualTo("Reggio di Calabria Centrale");
        assertThat(italian.apply("CAMP DE TARRAGONA")).isEqualTo("Camp de Tarragona");
        assertThat(italian.apply("MONTERONI D'ARBIA")).isEqualTo("Monteroni d'Arbia");
        assertThat(italian.apply("L'AQUILA")).isEqualTo("L'Aquila");
        assertThat(italian.apply("DI GIORGIO")).isEqualTo("Di Giorgio");
    }

    @Test
    void wordsAfterAnApostropheOrDotStartWithACapital() {
        assertThat(italian.apply("SANT'ANTIOCO")).isEqualTo("Sant'Antioco");
        assertThat(italian.apply("VILLA S.GIOVANNI")).isEqualTo("Villa S.Giovanni");
    }

    @Test
    void wordsWithDigitsKeepTheirCapitals() {
        assertThat(italian.apply("EU102 KM 59+108 MAKAS")).isEqualTo("EU102 Km 59+108 Makas");
    }

    @Test
    void namesAlreadyInMixedCaseStayAsTheyAre() {
        assertThat(italian.apply("Bolzano Casanova")).isEqualTo("Bolzano Casanova");
    }

    @Test
    void turkishNamesKeepTheirDottedAndDotlessI() {
        StationNameCasing turkish = StationNameCasing.forCapitalsFeed(Locale.forLanguageTag("tr"));

        assertThat(turkish.apply("SİRKECİ")).isEqualTo("Sirkeci");
        assertThat(turkish.apply("PINARLI DURAĞI")).isEqualTo("Pınarlı Durağı");
        assertThat(turkish.apply("İZMİR")).isEqualTo("İzmir");
    }

    @Test
    void feedWithMostNamesInCapitalsUsesItsAgencyLanguage() throws IOException {
        try (ZipFile feed = feedWithAgencyLanguage("tr")) {
            StationNameCasing casing = StationNameCasing.of(feed, List.of("SİRKECİ", "PINARLI", "Halkalı"));

            assertThat(casing.apply("PINARLI")).isEqualTo("Pınarlı");
        }
    }

    @Test
    void acronymsInAMixedCaseFeedStayInCapitals() throws IOException {
        try (ZipFile feed = feedWithAgencyLanguage("en")) {
            StationNameCasing casing = StationNameCasing.of(feed, List.of("ASDA", "Halfway House", "Brighton"));

            assertThat(casing.apply("ASDA")).isEqualTo("ASDA");
        }
    }

    private ZipFile feedWithAgencyLanguage(String language) throws IOException {
        Path zip = tempDir.resolve("gtfs_test.zip");
        try (OutputStream file = Files.newOutputStream(zip); ZipOutputStream out = new ZipOutputStream(file)) {
            out.putNextEntry(new ZipEntry("agency.txt"));
            out.write(("agency_id,agency_name,agency_url,agency_timezone,agency_lang\n"
                    + "A,Agency,http://example.com,Europe/Istanbul," + language + "\n").getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return new ZipFile(zip.toFile());
    }
}

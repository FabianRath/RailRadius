package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FeedGateTest {

    // zeta's services run from 2026-01-05 to 2026-03-29
    private static final LocalDate TODAY = LocalDate.of(2026, 2, 9);
    private static final LocalDate AFTER_ZETA = LocalDate.of(2026, 4, 9);

    @TempDir
    Path tempDir;

    @Test
    void sameFeedPassesWithoutNotes() throws IOException {
        FeedGate.Verdict verdict = verdict("stops.txt", UnaryOperator.identity());

        assertThat(verdict.problem()).isNull();
        assertThat(verdict.notes()).isEmpty();
    }

    @Test
    void feedWithFarFewerTrainsIsRefused() throws IOException {
        assertThat(verdict("trips.txt", text -> without(text, "ZR,WD,")).problem())
                .contains("trains a day in the next 4 weeks");
    }

    @Test
    void feedWhoseStationsAllMovedIsRefused() throws IOException {
        assertThat(verdict("stops.txt", text -> text.replace(",50.", ",50.02").replace(",49.9", ",49.92")).problem())
                .contains("stations over 500 m from where they were");
    }

    @Test
    void feedWithSwappedCoordinatesIsRefused() throws IOException {
        assertThat(verdict("stops.txt", text -> text.replaceAll("(?m)^(Z\\d+,[^,]+),([^,]+),([^,]+),", "$1,$3,$2,"))
                .problem()).contains("no longer serves 10 of 10 stations");
    }

    @Test
    void tripsWithoutStopsAreRefused() throws IOException {
        assertThat(verdict("stop_times.txt", text -> text.substring(0, text.length() / 2)).problem())
                .contains("trains lost their stops");
    }

    @Test
    void tripsWhoseServiceIsMissingFromTheCalendarAreRefused() throws IOException {
        // The loader runs them every day, so the feed looks fuller than before
        assertThat(verdict("calendar.txt", text -> without(text, "WE,")).problem())
                .contains("trains lost their stops or their days");
    }

    @Test
    void someTrainsAnHourLateAreRefused() throws IOException {
        assertThat(verdict("stop_times.txt", text -> text.replace("ZT8,09:50:00,09:50:00", "ZT8,10:50:00,10:50:00")
                .replace("ZT8,10:20:00,10:20:00", "ZT8,11:20:00,11:20:00")).problem())
                .contains("of the departures look moved by +60 min");
    }

    @Test
    void renamedStopsPassWithANote() throws IOException {
        Path renamed = zeta(name -> true, text -> text.replaceAll("\\bZ(\\d+),", "new$1,"));

        FeedGate.Verdict verdict = verdict(renamed, TODAY);

        assertThat(verdict.problem()).isNull();
        assertThat(verdict.notes()).containsExactly("stop IDs changed: 0% kept");
    }

    @Test
    void anyTrainsAreBetterThanThoseOfAnEndedFeedButNotAtWrongTimes() throws IOException {
        UnaryOperator<String> nextYear = text -> text.replace("20260329", "20270329");
        Path fewer = zeta(name -> true, text -> without(nextYear.apply(text), "ZR,WD,"));
        assertThat(verdict(fewer, AFTER_ZETA).problem()).isNull();

        Path late = zeta(name -> true, text -> nextYear.apply(text).replaceAll(",09:", ",10:"));
        assertThat(verdict(late, AFTER_ZETA).problem()).contains("moved by +60 min");
    }

    // The load would drop the whole feed
    @Test
    void aDamagedTranslationsFileCannotBeRead() throws IOException {
        Path folder = Files.createTempDirectory(tempDir, "translated");
        try (var files = Files.list(GtfsTestFixtures.resource("gtfs-mini/zeta"))) {
            for (Path file : files.toList()) Files.copy(file, folder.resolve(file.getFileName()));
        }
        Files.writeString(folder.resolve("translations.txt"), "table_name,field_name,language,translation\n");
        Path zip = Files.createTempFile(tempDir, "translated", ".zip");
        GtfsTestFixtures.zipFolder(folder, zip);
        damage(zip, "translations.txt");

        assertThatThrownBy(() -> profile(zip, TODAY)).isInstanceOf(IOException.class);
    }

    /** Overwrites the start of the entry's compressed bytes with a block type that deflate does not have. */
    private static void damage(Path zip, String entry) throws IOException {
        byte[] bytes = Files.readAllBytes(zip);
        // The first place the name stands is the entry's local header: 30 bytes, the name, the extra field, the data
        int name = new String(bytes, StandardCharsets.ISO_8859_1).indexOf(entry);
        bytes[name + entry.length() + bytes[name - 2]] = 0x07;
        Files.write(zip, bytes);
    }

    private FeedGate.Verdict verdict(String file, UnaryOperator<String> edit) throws IOException {
        return verdict(zeta(file::equals, edit), TODAY);
    }

    private FeedGate.Verdict verdict(Path download, LocalDate today) throws IOException {
        FeedGate gate = new FeedGate(new ThinningCheck(0.35), GtfsTestFixtures.countryLocator());
        return gate.judge(profile(download, today).orElseThrow(),
                profile(zeta(name -> false, UnaryOperator.identity()), today), today);
    }

    private static Optional<FeedProfile> profile(Path zip, LocalDate today) throws IOException {
        try (ZipFile zipFile = new ZipFile(zip.toFile())) {
            return FeedProfile.read(zipFile, "zeta", today);
        }
    }

    private static String without(String text, String lineStart) {
        return String.join("\n", text.lines().filter(line -> !line.startsWith(lineStart)).toList()) + "\n";
    }

    private Path zeta(Predicate<String> edited, UnaryOperator<String> edit) throws IOException {
        Path folder = Files.createTempDirectory(tempDir, "zeta");
        try (var files = Files.list(GtfsTestFixtures.resource("gtfs-mini/zeta"))) {
            for (Path file : files.toList()) {
                String text = Files.readString(file);
                String name = file.getFileName().toString();
                Files.writeString(folder.resolve(name), edited.test(name) ? edit.apply(text) : text);
            }
        }
        Path zip = Files.createTempFile(tempDir, "zeta", ".zip");
        GtfsTestFixtures.zipFolder(folder, zip);
        return zip;
    }
}

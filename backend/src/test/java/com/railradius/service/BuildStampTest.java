package com.railradius.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class BuildStampTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 26);

    @TempDir
    Path tempDir;

    private Path extract;
    private Path other;
    private List<Path> built;

    @BeforeEach
    void buildOnce() throws IOException {
        extract = Files.writeString(tempDir.resolve("extract.osm.pbf"), "track");
        other = Files.writeString(tempDir.resolve("other.osm.pbf"), "more track");
        built = List.of(Files.writeString(tempDir.resolve("network.bin"), "network"),
                Files.writeString(tempDir.resolve("network.bin.build.json"), "{}"));
        stamp("de,en", extract, other).write(built, TODAY);
    }

    @Test
    void theSameInputsNeedNoBuild() throws IOException {
        assertThat(stamp("de,en", extract, other).isOf(built, TODAY)).isTrue();
    }

    @Test
    void anInputWrittenAgainWithTheSameContentNeedsNoBuild() throws IOException {
        rewrite(extract, "track");

        assertThat(stamp("de,en", extract, other).isOf(built, TODAY)).isTrue();
    }

    @Test
    void aChangedAMissingAndAnotherInputEachNeedABuild() throws IOException {
        assertThat(stamp("de,en", extract).isOf(built, TODAY)).isFalse();
        assertThat(stamp("de,en", other, extract).isOf(built, TODAY)).isFalse();
        // The same size as before
        rewrite(extract, "trick");
        assertThat(stamp("de,en", extract, other).isOf(built, TODAY)).isFalse();
        rewrite(extract, "track");
        rewrite(other, "mere track");
        assertThat(stamp("de,en", extract, other).isOf(built, TODAY)).as("the last input too").isFalse();
    }

    @Test
    void aChangedValueNeedsABuild() throws IOException {
        assertThat(stamp("de,en,fr", extract, other).isOf(built, TODAY)).isFalse();
    }

    @Test
    void aReplacedOrRemovedOutputNeedsABuild() throws IOException {
        Files.writeString(built.getLast(), "[]");
        assertThat(stamp("de,en", extract, other).isOf(built, TODAY)).isFalse();
        Files.delete(built.getLast());
        assertThat(stamp("de,en", extract, other).isOf(built, TODAY)).isFalse();
    }

    @Test
    void aStampCutOffInAFilesLineNeedsABuild() throws IOException {
        Path stampFile = tempDir.resolve("network.bin.stamp");
        String whole = Files.readString(stampFile);
        Files.writeString(stampFile, whole.substring(0, whole.lastIndexOf('\t')));

        assertThat(stamp("de,en", extract, other).isOf(built, TODAY)).isFalse();
    }

    @Test
    void anOutputPastItsLastDayNeedsABuild() throws IOException {
        assertThat(stamp("de,en", extract, other).isOf(built, TODAY.plusDays(1))).isFalse();
    }

    @Test
    void theCodeOfAnotherToolNeedsABuild() throws IOException {
        BuildStamp stamp = BuildStamp.of(StationNameSources.class).value("languages", "de,en")
                .files(List.of(extract, other));

        assertThat(stamp.isOf(built, TODAY)).isFalse();
    }

    private static BuildStamp stamp(String languages, Path... extracts) throws IOException {
        return BuildStamp.of(TrackNetworkExtract.class).value("languages", languages).files(List.of(extracts));
    }

    private static void rewrite(Path file, String content) throws IOException {
        Files.writeString(file, content);
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().plusSeconds(60)));
    }

    @Test
    void anEmptyOrZeroedStampNeedsABuild() throws IOException {
        for (String damaged : new String[] {"", "\0\0\0\0"}) {
            Files.writeString(tempDir.resolve("network.bin.stamp"), damaged);

            assertThat(stamp("de,en", extract, other).isOf(built, TODAY)).isFalse();
        }
    }
}

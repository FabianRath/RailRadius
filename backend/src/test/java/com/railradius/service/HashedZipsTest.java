package com.railradius.service;

import com.railradius.util.ContentVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class HashedZipsTest {

    @TempDir
    Path tempDir;

    private Path remembered;
    private List<Path> zips;
    private BuildInfo served;

    @BeforeEach
    void setUp() throws IOException {
        remembered = tempDir.resolve("hashed-zips.json");
        zips = List.of(Files.writeString(tempDir.resolve("gtfs_a.zip"), "first"),
                Files.writeString(tempDir.resolve("gtfs_b.zip"), "second"));
        served = new BuildInfo(Instant.now(), HexFormat.of().formatHex(ContentVersion.sha256(zips)), List.of(), null);
    }

    @Test
    void zipsAreTheServedOnesAlsoWithNothingRemembered() throws IOException {
        assertThat(HashedZips.areOf(served, zips, remembered)).isTrue();
        assertThat(HashedZips.areOf(served, zips, remembered)).isTrue();
    }

    @Test
    void unchangedZipsAreNotReadAgain() throws IOException {
        HashedZips.remember(remembered, served.sourceHash(), HashedZips.list(zips));
        setContentUnnoticed(zips.getFirst(), "other");

        assertThat(HashedZips.areOf(served, zips, remembered)).isTrue();
    }

    @Test
    void anotherSizeIsAnotherContent() throws IOException {
        HashedZips.areOf(served, zips, remembered);
        Files.writeString(zips.getFirst(), "longer than before");

        assertThat(HashedZips.areOf(served, zips, remembered)).isFalse();
    }

    @Test
    void zipOfTheSameSizeButAnotherTimeIsRead() throws IOException {
        HashedZips.areOf(served, zips, remembered);
        Files.setLastModifiedTime(zips.getFirst(), FileTime.from(Instant.EPOCH));
        assertThat(HashedZips.areOf(served, zips, remembered)).isTrue();

        Files.writeString(zips.getFirst(), "other");
        assertThat(HashedZips.areOf(served, zips, remembered)).isFalse();
    }

    @Test
    void unreadableFileIsOnlyAReasonToReadTheZips() throws IOException {
        Files.writeString(remembered, "{");

        assertThat(HashedZips.areOf(served, zips, remembered)).isTrue();
    }

    private static void setContentUnnoticed(Path file, String sameLength) throws IOException {
        FileTime time = Files.getLastModifiedTime(file);
        Files.writeString(file, sameLength);
        Files.setLastModifiedTime(file, time);
    }
}

package com.railradius.service;

import com.railradius.util.ContentVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ZipsHashTest {

    @TempDir
    Path tempDir;

    @Test
    void zipsReadWhileTheyAreLoadedHaveTheHashOfTheirBytes() throws IOException {
        List<Path> zips = List.of(zip("a", "one"), zip("b", "two"));

        assertThat(ZipsHash.start(zips).of(zips)).isEqualTo(ContentVersion.sha256(zips))
                .isNotEqualTo(ContentVersion.sha256(zips.reversed()));
    }

    @Test
    void aZipReplacedDuringTheLoadIsHashedAsItIsAtTheEnd() throws IOException {
        List<Path> zips = List.of(zip("a", "one"), zip("b", "two"));
        ZipsHash hash = ZipsHash.start(zips);
        hash.of(zips);
        zip("b", "another");

        assertThat(hash.of(zips)).isEqualTo(ContentVersion.sha256(zips));
    }

    @Test
    void aZipMissingAtTheStartIsHashedAtTheEnd() throws IOException {
        List<Path> zips = List.of(zip("a", "one"), tempDir.resolve("b"));
        ZipsHash hash = ZipsHash.start(zips);

        assertThatThrownBy(() -> hash.of(zips)).isInstanceOf(IOException.class);
        zip("b", "two");
        assertThat(hash.of(zips)).isEqualTo(ContentVersion.sha256(zips));
    }

    private Path zip(String name, String content) throws IOException {
        return Files.writeString(tempDir.resolve(name), content);
    }
}

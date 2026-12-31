package com.railradius.service;

import com.railradius.util.BestGzipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class BrotliToolTest {

    // A JVM takes longer to start than this only on a machine that hangs itself
    private static final Duration ENOUGH = Duration.ofMinutes(1);

    @TempDir
    Path tempDir;

    static BrotliTool fake(String behaviour, Duration timeout) {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return new BrotliTool(List.of(java, "-cp", "target/test-classes", FakeBrotli.class.getName(), behaviour),
                timeout);
    }

    @Test
    void compressesWhatTheGzippedFileHolds() throws IOException {
        fake("copy", ENOUGH).compress(gzipped("timetable"), tempDir.resolve("file.br"));

        assertThat(tempDir.resolve("file.br")).hasContent("timetable");
        assertThat(files()).containsExactlyInAnyOrder("file.gz", "file.br");
    }

    @ParameterizedTest
    @ValueSource(strings = {"fail", "hang"})
    void aToolThatFailsOrHangsLeavesNoFile(String behaviour) throws IOException {
        Duration timeout = behaviour.equals("hang") ? Duration.ofSeconds(1) : ENOUGH;

        fake(behaviour, timeout).compress(gzipped("timetable"), tempDir.resolve("file.br"));

        assertThat(files()).containsExactly("file.gz");
    }

    @Test
    void aMissingToolLeavesNoFile() throws IOException {
        new BrotliTool(List.of("no-such-brotli"), ENOUGH).compress(gzipped("timetable"), tempDir.resolve("file.br"));

        assertThat(files()).containsExactly("file.gz");
    }

    private Path gzipped(String text) throws IOException {
        Path file = tempDir.resolve("file.gz");
        try (OutputStream out = new BestGzipOutputStream(Files.newOutputStream(file))) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return file;
    }

    private List<String> files() throws IOException {
        try (Stream<Path> files = Files.list(tempDir)) {
            return files.map(file -> file.getFileName().toString()).toList();
        }
    }
}

package com.railradius.service;

import com.railradius.service.LandscapeField.Grid;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.IntStream;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Reads the bytes that {@code scripts/test/water-mask-test.mjs} holds the script to. */
class WaterMaskTest {

    @TempDir
    Path tempDir;

    @Test
    void samplesTheMaskByPlace() throws IOException {
        Path file = mask(sample().get("hex").asString());

        // The mask's 5 x 3 cells, and a column and a row beyond them
        assertThat(water(WaterMask.over(file, new Grid(0.5, 0.25, 0.001, 6, 4, 1)), 6))
                .containsExactly("0,0", "4,0", "2,1", "1,2", "4,2");
        // A grid of wider cells, which starts beside the mask's cells: each sample takes the nearest one
        assertThat(water(WaterMask.over(file, new Grid(0.5004, 0.2504, 0.002, 3, 2, 2)), 3))
                .containsExactly("0,0", "2,0", "2,1");
    }

    @Test
    void refusesAFileThatIsNoMask() throws IOException {
        Path file = mask(sample().get("hex").asString().substring(0, 74));

        assertThatThrownBy(() -> WaterMask.over(file, new Grid(0.5, 0.25, 0.001, 1, 1, 1)))
                .isInstanceOf(IOException.class);
    }

    private static List<String> water(boolean[] water, int width) {
        return IntStream.range(0, water.length).filter(i -> water[i]).mapToObj(i -> i % width + "," + i / width)
                .toList();
    }

    private Path mask(String hex) throws IOException {
        Path file = tempDir.resolve("water-mask.bin");
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(file))) {
            out.write(HexFormat.of().parseHex(hex));
        }
        return file;
    }

    private static JsonNode sample() throws IOException {
        try (InputStream in = WaterMaskTest.class.getResourceAsStream("/water-mask-sample.json")) {
            return new ObjectMapper().readTree(in);
        }
    }
}

package com.railradius.service;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The app's list, which the tests' own replaces on the classpath. */
class TrainNumberFeedsTest {

    // Their numbers are used twice a day: a join by them would make a train that does not exist
    @Test
    void feedsWhoseNumbersNameNoTrainJoinNothingByThem() throws IOException {
        assertThat(lines()).map(line -> line.split(";")[0])
                .doesNotContain("great-britain", "ireland", "china", "mta-lirr", "mta-mnr");
    }

    // Regional trains keep their number over a connection with a change
    @Test
    void germanLinesNeedTheFeedsBlockToo() throws IOException {
        assertThat(lines()).contains("germany;DE");
    }

    private static List<String> lines() throws IOException {
        return Files.readAllLines(Path.of("src/main/resources/train-number-feeds.txt")).stream()
                .filter(line -> !line.startsWith("#")).toList();
    }
}

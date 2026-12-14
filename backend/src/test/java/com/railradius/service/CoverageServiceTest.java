package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class CoverageServiceTest {

    // lambda's only service, given dates that all lie before the fixtures' today (1 January 2026)
    private static final String EXPIRED_CALENDAR = """
            service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,end_date
            WD,1,1,1,1,1,1,1,20251101,20251213
            """;

    @TempDir
    Path tempDir;

    @Test
    void coverageListsTheHomeCountryOfEveryFeed() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "kappa", "lambda");

        // kappa's K4 lies in LA but stays a kappa station; it must not make LA kappa's country
        assertThat(new CoverageService(graph).coverage(NetworkMode.LIVE).getCountries()).containsExactly("KA", "LA");
    }

    // An expired feed keeps its stations but no trip, so its country has no train to show (#211)
    @Test
    void coverageLeavesOutTheCountryOfAFeedWithNoTripLeft() throws IOException {
        Path expiredLambda = Files.createDirectories(tempDir.resolve("expired-lambda"));
        try (Stream<Path> files = Files.list(GtfsTestFixtures.resource("gtfs-mini/lambda"))) {
            for (Path file : files.toList()) {
                Files.copy(file, expiredLambda.resolve(file.getFileName()));
            }
        }
        Files.writeString(expiredLambda.resolve("calendar.txt"), EXPIRED_CALENDAR);
        GtfsTestFixtures.zipFolder(expiredLambda,
                Files.createDirectories(tempDir.resolve("gtfs")).resolve("gtfs_lambda.zip"));

        TransitGraph graph = GtfsTestFixtures.load(tempDir, LocalDate.of(2026, 1, 1), "kappa");

        assertThat(graph.getAllStations()).containsKey("lambda:L2");
        assertThat(new CoverageService(graph).coverage(NetworkMode.LIVE).getCountries()).containsExactly("KA");
    }

    @Test
    void emptyGraphCoversNoCountry() {
        assertThat(new CoverageService(new TransitGraph()).coverage(NetworkMode.LIVE).getCountries()).isEmpty();
    }
}

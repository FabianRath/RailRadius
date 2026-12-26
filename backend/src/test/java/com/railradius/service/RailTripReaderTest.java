package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;

class RailTripReaderTest {

    @TempDir
    Path tempDir;

    @Test
    void theCategoryOfAFeedsColumnIsShownAsPassengersKnowIt() throws IOException {
        RailTripReader.RailTrip trip = trip("france", "trip_id", "OCESN4091F1187_F:TRN:FR:Line::x", "4091");

        assertThat(trip.info().trainNumber()).isEqualTo("OUIGO 4091");
    }

    // The rare-train filter counts trains by the feed's number: without it, two trains would count as one
    @Test
    void aNumberThatTheNameRulesDropStillTellsTrainsApart() throws IOException {
        RailTripReader.RailTrip trip = trip("denmark", null, "T1", "611215");

        assertThat(trip.info().trainNumber()).isNull();
        assertThat(trip.feedNumber()).isEqualTo("611215");
    }

    private RailTripReader.RailTrip trip(String source, String categoryColumn, String tripId, String number)
            throws IOException {
        Path feed = Files.createDirectories(tempDir.resolve("feed"));
        Files.writeString(feed.resolve("trips.txt"),
                "route_id,service_id,trip_id,trip_short_name\nR,S,%s,%s\n".formatted(tripId, number));
        Path zip = tempDir.resolve("feed.zip");
        GtfsTestFixtures.zipFolder(feed, zip);
        RailTripReader.RailRoute route = new RailTripReader.RailRoute("R", null, null, null, null);
        try (ZipFile zipFile = new ZipFile(zip.toFile())) {
            return RailTripReader.loadRailTrips(zipFile, Map.of("R", route), categoryColumn, DataQuality.EXACT,
                    source, new TwoLanguageNames(),
                    new RailServices.Counter(Map.of(), Set.of(), TripFrequencies.NONE)).get(tripId);
        }
    }
}

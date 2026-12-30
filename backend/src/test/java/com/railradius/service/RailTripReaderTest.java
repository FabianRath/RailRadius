package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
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

    // A rule file line or a split gone wrong would show Thai stations as "local;English", with the operator in front
    @Test
    void aFeedWithTwoLanguagesInOneFieldIsSplitAndItsStopsLoseTheOperatorInFront() {
        TwoLanguageNames names = new TwoLanguageNames();

        assertThat(names.stopName("testthai", "TR กรุงเทพ;TR Bangkok"))
                .contains(new TwoLanguageNames.StopName("กรุงเทพ", "Bangkok"));
        assertThat(names.english("testthai", "เชียงใหม่;Chiang Mai")).isEqualTo("Chiang Mai");
        assertThat(names.stopName("germany", "A;B")).isEmpty();
        assertThat(names.english("germany", "A;B")).isEqualTo("A;B");
    }

    private RailTripReader.RailTrip trip(String source, String categoryColumn, String tripId, String number)
            throws IOException {
        Path zip = GtfsTestFixtures.zipOf(tempDir, Map.of("trips.txt",
                "route_id,service_id,trip_id,trip_short_name\nR,S,%s,%s\n".formatted(tripId, number)));
        RailTripReader.RailRoute route = new RailTripReader.RailRoute("R", null, null, null, null, null);
        try (ZipFile zipFile = new ZipFile(zip.toFile())) {
            return RailTripReader.loadRailTrips(zipFile, Map.of("R", route), categoryColumn, DataQuality.EXACT,
                    source, new TwoLanguageNames(),
                    new RailServices.Counter(Map.of(), Set.of(), new TripFrequencies(Map.of()))).get(tripId);
        }
    }
}

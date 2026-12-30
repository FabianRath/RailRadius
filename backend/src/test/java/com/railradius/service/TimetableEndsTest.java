package com.railradius.service;

import com.railradius.dto.TimetableEnd;
import com.railradius.util.GtfsTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Map;

import static com.railradius.service.GtfsTestFixtures.countries;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Two feeds of the made-up country KA (borders.geojson) and one of LA, each with trains A - B that run out on a day of
 * their own, while the app goes on serving what it loaded on 1 January 2026.
 */
class TimetableEndsTest {

    private static final LocalDate LOADED = LocalDate.of(2026, 1, 1);
    private static final LocalDate WEST_END = LocalDate.of(2026, 1, 10);
    private static final LocalDate EAST_END = LocalDate.of(2026, 1, 20);
    private static final LocalDate OTHER_COUNTRY_END = LocalDate.of(2026, 3, 31);

    @TempDir
    Path tempDir;

    private LocalDate today = LOADED;
    private final TransitGraph graph =
            new TransitGraph(() -> today.atStartOfDay(GtfsTime.REFERENCE_ZONE).toInstant());

    @Test
    void aTimetableThatStillRunsHasNoEnd() throws IOException {
        ServedSummaries summaries = load();
        today = WEST_END;

        assertThat(end(summaries, "west:A")).isEqualTo(new TimetableEnd());
        // No train leaves the last station on any day, which is no end either
        assertThat(end(summaries, "west:B")).isEqualTo(new TimetableEnd());
        assertThat(summaries.timetableEnd("west:NOWHERE", NetworkMode.LIVE)).isEmpty();
    }

    @Test
    void whereOnlyAPartOfACountryRanOutTheCountryIsNotNamed() throws IOException {
        ServedSummaries summaries = load();
        today = WEST_END.plusDays(1);

        assertThat(end(summaries, "west:A")).isEqualTo(new TimetableEnd(WEST_END, null));
        assertThat(end(summaries, "east:A")).isEqualTo(new TimetableEnd());
        assertThat(summaries.coverage(NetworkMode.LIVE).getCountries()).containsExactly("KA", "LA");
    }

    @Test
    void aCountryWhoseLastTimetableRanOutIsNamedAndNoLongerCovered() throws IOException {
        ServedSummaries summaries = load();
        assertThat(summaries.coverage(NetworkMode.LIVE).getCountries()).containsExactly("KA", "LA");
        today = EAST_END.plusDays(1);

        // Also at a station whose own trains had run out before
        assertThat(end(summaries, "west:A")).isEqualTo(new TimetableEnd(EAST_END, "KA"));
        assertThat(end(summaries, "east:A")).isEqualTo(new TimetableEnd(EAST_END, "KA"));
        assertThat(end(summaries, "other:A")).isEqualTo(new TimetableEnd());
        assertThat(summaries.coverage(NetworkMode.LIVE).getCountries()).containsExactly("LA");
        // The network reach ignores days, so it still finds the stations
        assertThat(summaries.coverage(NetworkMode.NETWORK).getCountries()).containsExactly("KA", "LA");
        assertThat(summaries.timetableEnd("east:A", NetworkMode.NETWORK)).contains(new TimetableEnd());
    }

    // Data loaded after the end keeps the trains for the theoretical mode only
    @Test
    void aTimetableThatHadRunOutBeforeTheLoadHasItsLastDay() throws IOException {
        today = EAST_END.plusDays(5);
        ServedSummaries summaries = load();

        assertThat(end(summaries, "east:A")).isEqualTo(new TimetableEnd(EAST_END, "KA"));
        assertThat(summaries.timetableEnd("east:A", NetworkMode.THEORETICAL)).contains(new TimetableEnd());
        assertThat(countries(graph, NetworkMode.LIVE)).containsExactly("LA");
        assertThat(countries(graph, NetworkMode.THEORETICAL)).containsExactly("KA", "LA");
    }

    private static TimetableEnd end(ServedSummaries summaries, String stationId) {
        return summaries.timetableEnd(stationId, NetworkMode.LIVE).orElseThrow();
    }

    private ServedSummaries load() throws IOException {
        Path gtfs = Files.createDirectories(tempDir.resolve("gtfs"));
        Files.move(feed("west", 30.1, WEST_END), gtfs.resolve("gtfs_west.zip"));
        Files.move(feed("east", 30.6, EAST_END), gtfs.resolve("gtfs_east.zip"));
        Files.move(feed("other", 31.5, OTHER_COUNTRY_END), gtfs.resolve("gtfs_other.zip"));
        GtfsTestFixtures.dataService(tempDir, graph).loadFromFiles();
        return GtfsTestFixtures.servedSummaries(graph);
    }

    /** A daily train A - B from November on, two stations ~14 km apart. */
    private Path feed(String name, double longitude, LocalDate lastDay) throws IOException {
        return GtfsTestFixtures.zipOf(Files.createDirectory(tempDir.resolve(name)), Map.of(
                "stops.txt", "stop_id,stop_name,stop_lat,stop_lon\nA,%1$s Town,50.4,%2$s\nB,%1$s Lake,50.5,%2$s\n"
                        .formatted(name, longitude + 0.05),
                "routes.txt", "route_id,route_short_name,route_type\nR,R9,2\n",
                "trips.txt", "route_id,service_id,trip_id\nR,S,T\n",
                "calendar.txt", "service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,"
                        + "end_date\nS,1,1,1,1,1,1,1,20251103," + lastDay.toString().replace("-", "") + "\n",
                "stop_times.txt", "trip_id,arrival_time,departure_time,stop_id,stop_sequence\n"
                        + "T,12:00:00,12:00:00,A,1\nT,12:30:00,12:30:00,B,2\n"));
    }
}

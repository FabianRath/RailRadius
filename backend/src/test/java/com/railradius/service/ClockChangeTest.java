package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Trains around the days on which clocks change, those of the reference clock and of other zones. */
class ClockChangeTest {

    private static final String MIDTOWN = "m";
    private static final String END = "e";

    @TempDir
    Path tempDir;

    // Leaves half an hour after the first train arrives by the times alone. In the night to 28 March 2027 the second
    // train's service day starts 23 hours after the first one's: it is gone. In October it comes an hour later
    @ParameterizedTest
    @CsvSource({"2027-03-20, 2027-03-27", "2027-10-20, 2027-10-30"})
    void aChangeOverTheNightInWhichTheClocksChangeIsNotOffered(LocalDate today, LocalDate eveningBefore)
            throws IOException {
        TransitGraph graph = load(today, "Europe/Berlin",
                new Train("1", "s", "23:00:00", MIDTOWN, "23:50:00", today, today.plusDays(60)),
                new Train("2", MIDTOWN, "00:20:00", END, "00:50:00", today, today.plusDays(60)));

        for (SearchHorizon horizon : SearchHorizon.values()) {
            assertThat(dates(graph, horizon)).as("%s", horizon)
                    .contains(today, eveningBefore.minusDays(1), eveningBefore.plusDays(1))
                    .doesNotContain(eveningBefore);
        }
    }

    // The same with a night train that left the evening before and is caught after midnight
    @Test
    void norIsAChangeToATrainOfTheEveningBefore() throws IOException {
        LocalDate today = LocalDate.of(2027, 3, 20);
        TransitGraph graph = load(today, "Europe/Berlin",
                new Train("1", "s", "00:10:00", MIDTOWN, "00:30:00", today, today.plusDays(60)),
                new Train("2", MIDTOWN, "24:50:00", END, "25:20:00", today, today.plusDays(60)));

        assertThat(dates(graph, SearchHorizon.FOUR_WEEKS))
                .contains(LocalDate.of(2027, 3, 27), LocalDate.of(2027, 3, 29))
                .doesNotContain(LocalDate.of(2027, 3, 28));
    }

    @Test
    void aStationThatIsReachedOnlyOverThatNightIsNotFound() throws IOException {
        LocalDate today = LocalDate.of(2027, 3, 20);
        LocalDate sunday = LocalDate.of(2027, 3, 28);
        TransitGraph graph = load(today, "Europe/Berlin",
                new Train("1", "s", "23:00:00", MIDTOWN, "23:50:00", today, today.plusDays(60)),
                new Train("2", MIDTOWN, "00:20:00", END, "00:50:00", sunday, sunday));

        assertThat(GtfsTestFixtures.journeys(search(graph, SearchHorizon.FOUR_WEEKS)).keySet())
                .contains("feed:" + MIDTOWN).doesNotContain("feed:" + END);
    }

    private static List<LocalDate> dates(TransitGraph graph, SearchHorizon horizon) {
        return search(graph, horizon).rideList("feed:" + END).runningDays().epochDays()
                .mapToObj(LocalDate::ofEpochDay).toList();
    }

    private static CompactResult search(TransitGraph graph, SearchHorizon horizon) {
        return GtfsTestFixtures.search(graph).search(new SearchOptions("feed:s", 1, 5, 180, NetworkMode.LIVE, horizon),
                NativeReachabilitySearch.NO_DEADLINE, round -> { });
    }

    /** A daily train between two stations, by the times of its feed; its number is its trip's name. */
    private record Train(String number, String from, String departure, String to, String arrival, LocalDate firstDay,
                         LocalDate lastDay) {}

    private TransitGraph load(LocalDate today, String zone, Train... trains) throws IOException {
        Files.move(GtfsTestFixtures.zipOf(Files.createDirectory(tempDir.resolve("feed")), Map.of(
                "agency.txt", "agency_id,agency_name,agency_url,agency_timezone\nA,Rail,https://example.org," + zone
                        + "\n",
                "stops.txt", "stop_id,stop_name,stop_lat,stop_lon\ns,Start,47.1,17.1\nm,Midtown,47.4,17.4\n"
                        + "e,End,47.7,17.7\n",
                "routes.txt", "route_id,route_short_name,route_type\nR,R9,2\n",
                "trips.txt", lines("route_id,service_id,trip_id,trip_short_name", trains, train ->
                        "R,%1$s,%1$s,%1$s".formatted(train.number())),
                "calendar.txt", lines("service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,"
                        + "end_date", trains, train -> "%s,1,1,1,1,1,1,1,%s,%s".formatted(train.number(),
                        gtfsDate(train.firstDay()), gtfsDate(train.lastDay()))),
                "stop_times.txt", lines("trip_id,arrival_time,departure_time,stop_id,stop_sequence", trains, train ->
                        "%1$s,%2$s,%2$s,%3$s,1\n%1$s,%4$s,%4$s,%5$s,2".formatted(train.number(), train.departure(),
                                train.from(), train.arrival(), train.to())))),
                Files.createDirectories(tempDir.resolve("gtfs")).resolve("gtfs_feed.zip"));
        return GtfsTestFixtures.load(tempDir, today);
    }

    private static String gtfsDate(LocalDate date) {
        return date.toString().replace("-", "");
    }

    private static String lines(String header, Train[] trains, Function<Train, String> line) {
        return Stream.concat(Stream.of(header), Stream.of(trains).map(line)).collect(Collectors.joining("\n", "", "\n"));
    }
}

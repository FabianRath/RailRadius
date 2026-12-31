package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class PastDaysTest {

    // Inside the calendar feeds' days (eta: January, zeta and theta: 5 Jan – 29 Mar 2026), and after all of them
    private static final List<LocalDate> LATER_DAYS = List.of(LocalDate.of(2026, 1, 10), LocalDate.of(2026, 1, 28),
            LocalDate.of(2026, 3, 20), LocalDate.of(2026, 4, 1));
    // HT12 runs daily from 5 to 31 January: on 4 days from here on, fewer than a regular train needs
    private static final LocalDate ETA_LATE_JANUARY = LocalDate.of(2026, 1, 28);

    @TempDir
    Path tempDir;

    // Without testamerica: its trips have no calendar, so they move by the clock difference of the day they are loaded
    // on (FeedClock), which is an hour less while only America has summer time
    static List<List<String>> feedCombinations() {
        return SearchSnapshotTest.feedCombinations().stream()
                .map(feeds -> feeds.stream().filter(feed -> !feed.equals("testamerica")).toList()).distinct().toList();
    }

    /**
     * Same result (#45): searched on a later day, a store loaded on that day, read back from the store file, or read
     * from the browser file, finds what the store with every day finds on that day.
     */
    @ParameterizedTest
    @MethodSource("feedCombinations")
    void aStoreWithoutPastDaysFindsTheSameResultOnEveryLaterDay(List<String> feeds) throws IOException {
        String[] feedFolders = feeds.toArray(String[]::new);
        BinaryCacheStore.BinaryCacheData everyDay = GtfsTestFixtures.network(tempDir.resolve("every-day"),
                feedFolders).servedData((int) GtfsTestFixtures.TODAY.toEpochDay());
        for (LocalDate today : LATER_DAYS) {
            Path dir = tempDir.resolve(today.toString());
            TransitGraph withEveryDay = TransitGraph.withToday(today);
            withEveryDay.serve(everyDay);
            String expected = sameResult(withEveryDay);

            TransitGraph loaded = GtfsTestFixtures.load(dir, today, feedFolders);
            TransitGraph readBack = TransitGraph.withToday(today);
            readBack.serve(GtfsTestFixtures.binaryCacheStore(dir).load().orElseThrow());

            assertThat(sameResult(loaded)).as("loaded on %s", today).isEqualTo(expected);
            assertThat(sameResult(readBack)).as("read back on %s", today).isEqualTo(expected);
            for (StoreRegion region : StoreRegion.of(loaded.served())) {
                Path browserFile = dir.resolve(region.name() + ".bin");
                BrowserDataFileTest.write(loaded.served(), region, browserFile);
                TransitGraph browser = TransitGraph.withToday(today);
                BrowserDataReader.serve(browser, BrowserDataReader.read(browserFile));

                // A region that holds every station starts the searches that expected holds already
                List<String> starts = BrowserDataFileTest.startIds(loaded.served(), region);
                String inRegion = starts.equals(withEveryDay.getAllStations().keySet().stream().sorted().toList())
                        ? expected
                        : SearchSnapshotTest.dump(withEveryDay, SearchSnapshot.RideFormat.STATIONS_AND_TIMES,
                                NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS, starts);
                assertThat(sameResult(browser)).as("browser file of %s on %s", region.name(), today)
                        .isEqualTo(inRegion);
            }
        }
    }

    // DAY arrives at 00:15, and NIGHT, which set off the evening before, goes on at 24:31: today's journey changes to
    // yesterday's train, which the store loaded today must still hold (#445)
    @Test
    void aJourneyThatCatchesATrainOfYesterdayEveningRunsToday() throws IOException {
        LocalDate today = LocalDate.of(2026, 1, 10);
        Files.move(GtfsTestFixtures.zipOf(tempDir, Map.of(
                "stops.txt", "stop_id,stop_name,stop_lat,stop_lon\nA,Start,47.1,17.1\nB,Midtown,47.4,17.4\n"
                        + "C,Far,47.0,17.9\nD,End,47.7,17.7\n",
                "routes.txt", "route_id,route_short_name,route_type\nR,R9,2\n",
                "trips.txt", "route_id,service_id,trip_id\nR,S,DAY\nR,S,NIGHT\n",
                "calendar.txt", "service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,"
                        + "end_date\nS,1,1,1,1,1,1,1,20260101,20260331\n",
                "stop_times.txt", """
                        trip_id,arrival_time,departure_time,stop_id,stop_sequence
                        DAY,00:05:00,00:05:00,A,1
                        DAY,00:15:00,00:15:00,B,2
                        NIGHT,22:00:00,22:00:00,C,1
                        NIGHT,24:30:00,24:31:00,B,2
                        NIGHT,25:00:00,25:00:00,D,3
                        """)), Files.createDirectories(tempDir.resolve("gtfs")).resolve("gtfs_feed.zip"));
        TransitGraph graph = GtfsTestFixtures.load(tempDir, today);

        for (SearchHorizon horizon : SearchHorizon.values()) {
            CompactResult.RideList rides = GtfsTestFixtures.search(graph)
                    .search(new SearchOptions("feed:A", 1, 5, 180, NetworkMode.LIVE, horizon),
                            NativeReachabilitySearch.NO_DEADLINE, round -> { }).rideList("feed:D");

            assertThat(LocalDate.ofEpochDay(rides.runningDays().firstEpochDay())).as("%s", horizon).isEqualTo(today);
            // Its own days too: it is boarded today, after midnight
            assertThat(rides.rideDays().getLast().days().firstEpochDay()).isEqualTo((int) today.toEpochDay() - 1);
        }
        // A journey's own first train still sets off today at the earliest (B31)
        CompactResult fromTheNightTrain = GtfsTestFixtures.liveResult(graph, "feed:C", 0);
        assertThat(LocalDate.ofEpochDay(fromTheNightTrain.rideList("feed:D").runningDays().firstEpochDay()))
                .isEqualTo(today);
    }

    @Test
    void tripsWithNoDayFromTodayOnAreGoneAndTheRestKeepOnlyTheirDaysFromToday() throws IOException {
        int today = (int) ETA_LATE_JANUARY.toEpochDay();
        TimetableStore everyDay = GtfsTestFixtures.network(tempDir.resolve("every-day"), "eta", "zeta")
                .servedData((int) GtfsTestFixtures.TODAY.toEpochDay()).store();

        TimetableStore store = GtfsTestFixtures.load(tempDir.resolve("late"), ETA_LATE_JANUARY, "eta", "zeta")
                .timetableStore();

        assertThat(store.tripCount()).isLessThan(everyDay.tripCount());
        for (int trip = 0; trip < store.tripCount(); trip++) {
            ServiceDays days = store.dayPatterns().days(store.dayPattern(trip));
            assertThat(days.isEmpty()).as(store.tripId(trip)).isFalse();
            assertThat(days.epochDays().min().orElseThrow()).as(store.tripId(trip)).isGreaterThanOrEqualTo(today);
        }
        List<String> keptIds = IntStream.range(0, store.tripCount()).mapToObj(store::tripId).toList();
        // SPLITA and SPLITB end on 15 January, ZT1 (weekdays) runs until 27 March
        assertThat(keptIds).doesNotContain("eta:HT6", "eta:HT7", "eta:HT9", "eta:HT10").contains("zeta:ZT1");
    }

    // Counted over its 27 January days, HT12's departure at H1 is regular; counted from the 28th on, it wouldn't be
    @Test
    void aDepartureRegularOnlyWithItsPastDaysStaysRegular() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, ETA_LATE_JANUARY, "eta");

        CompactResult result = GtfsTestFixtures.liveResult(graph, "eta:H1", 0);

        assertThat(result.path("eta:H7")).get().returns(30, CompactResult.PathSummary::durationMinutes);
    }

    // All of zeta's days are past on 1 April: its trips stay only for the theoretical mode (#280), and count none
    // (#211)
    @Test
    void stationsOfAFeedWithOnlyPastDaysCountNoTrip() throws IOException {
        TransitGraph allPast = GtfsTestFixtures.load(tempDir, LocalDate.of(2026, 4, 1), "zeta");

        TimetableStore store = allPast.timetableStore();
        assertThat(IntStream.range(0, store.tripCount())).allMatch(trip -> !store.ridesIn(NetworkMode.LIVE, trip));
        for (String stopId : allPast.getAllStations().keySet()) {
            assertThat(allPast.stoppingTripCount(stopId, NetworkMode.LIVE)).as(stopId).isZero();
            assertThat(allPast.nextStationCount(stopId)).as(stopId).isZero();
        }
    }

    // Saturday 28 March: the weekday trains have run their last, so ZT9 no longer leaves Z7, while ZT8 still reaches it
    @Test
    void stationCountsLeaveOutTheTripsWithOnlyPastDays() throws IOException {
        TransitGraph everyDay = GtfsTestFixtures.load(tempDir.resolve("every-day"), "zeta");

        TransitGraph lastWeekend = GtfsTestFixtures.load(tempDir.resolve("last-weekend"), LocalDate.of(2026, 3, 28),
                "zeta");

        assertThat(everyDay.nextStationCount("zeta:Z7")).isEqualTo(1);
        assertThat(lastWeekend.nextStationCount("zeta:Z7")).isZero();
        assertThat(lastWeekend.stoppingTripCount("zeta:Z7", NetworkMode.LIVE))
                .isEqualTo(everyDay.stoppingTripCount("zeta:Z7", NetworkMode.LIVE) - 1);
    }

    private static String sameResult(TransitGraph graph) throws IOException {
        return SearchSnapshotTest.dump(graph, SearchSnapshot.RideFormat.STATIONS_AND_TIMES);
    }
}

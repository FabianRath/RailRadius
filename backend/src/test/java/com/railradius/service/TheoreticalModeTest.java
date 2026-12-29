package com.railradius.service;

import com.railradius.dto.JourneyLeg;
import com.railradius.dto.ReachableStation;
import com.railradius.model.Station;
import com.railradius.service.SearchRequestValidator.SearchRequest;
import com.railradius.util.StopIds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static com.railradius.service.GtfsTestFixtures.VISITOR;
import static com.railradius.service.GtfsTestFixtures.liveOptions;
import static java.time.temporal.ChronoUnit.DAYS;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The theoretical network mode (#280) on beta + mu. mu's calendar ended on 31 December 2025, before the fixtures'
 * today, so its trips run on a rolling calendar that only the theoretical mode rides: from beta's B2, merged into
 * mu's M1 (Beta City, which has a train leaving), MT1 (weekdays) and MT2 (daily) run on to M2 and M3.
 */
class TheoreticalModeTest {

    private static final String START_ID = "beta:B1";
    private static final int MAX_TRANSFERS = 2;
    private static final LocalDate MU_LAST_DAY = LocalDate.of(2025, 12, 31);

    @TempDir
    Path tempDir;

    @Test
    void onlyAnExpiredFeedsTripsAreTheoretical() throws IOException {
        RailNetwork network = GtfsTestFixtures.network(tempDir, "beta", "mu");

        assertThat(TestNetwork.tripIds(network).stream().filter(tripId -> TestNetwork.isTheoretical(network, tripId)))
                .containsExactlyInAnyOrder("mu:MT1", "mu:MT2");
    }

    @Test
    void aLiveSearchFindsWhatItFindsWithoutTheExpiredFeed() throws IOException {
        TransitGraph withoutMu = GtfsTestFixtures.load(tempDir.resolve("beta"), "beta");
        TransitGraph withMu = GtfsTestFixtures.load(tempDir.resolve("beta-mu"), "beta", "mu");

        Map<String, CompactResult.PathSummary> live = paths(withMu, NetworkMode.LIVE);

        // B2 is merged into M1, so only its ID differs
        assertThat(live.keySet()).containsExactly("beta:B1", "mu:M1");
        assertThat(List.copyOf(live.values())).isEqualTo(List.copyOf(paths(withoutMu, NetworkMode.LIVE).values()));
    }

    @Test
    void aTheoreticalSearchAlsoRidesTheExpiredFeedAndMarksItsStationsEstimated() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "beta", "mu");

        Map<String, CompactResult.PathSummary> theoretical = paths(graph, NetworkMode.THEORETICAL);

        assertThat(theoretical.keySet()).containsExactly("beta:B1", "mu:M1", "mu:M2", "mu:M3");
        assertThat(theoretical.get("mu:M3").estimated()).isTrue();
        assertThat(theoretical.get("mu:M1")).isEqualTo(paths(graph, NetworkMode.LIVE).get("mu:M1"));
        assertThat(theoretical.get("mu:M1").estimated()).isFalse();
    }

    // One train in two feeds, now on Mondays only, and daily in the expired one
    @Test
    void anExpiredTwinsDaysCountOnlyInTheTheoreticalMode() throws IOException {
        Path gtfs = Files.createDirectories(tempDir.resolve("gtfs"));
        Files.move(trainFeed("live", "1,0,0,0,0,0,0,20260101,20260331"), gtfs.resolve("gtfs_live.zip"));
        Files.move(trainFeed("old", "1,1,1,1,1,1,1,20251103,20251231"), gtfs.resolve("gtfs_old.zip"));
        TransitGraph graph = GtfsTestFixtures.load(tempDir);

        assertThat(directTrainsDays(graph, NetworkMode.LIVE).epochDays().mapToObj(LocalDate::ofEpochDay)).hasSize(4)
                .allMatch(day -> day.getDayOfWeek() == DayOfWeek.MONDAY);
        assertThat(directTrainsDays(graph, NetworkMode.THEORETICAL).dayCount())
                .isEqualTo(SearchHorizon.FOUR_WEEKS_DAYS);
    }

    private Path trainFeed(String name, String calendar) throws IOException {
        return GtfsTestFixtures.zipOf(Files.createDirectory(tempDir.resolve(name)), Map.of(
                "stops.txt", "stop_id,stop_name,stop_lat,stop_lon\nA,Mu Town,47.4,17.6\nB,Mu Lake,47.3,17.7\n",
                "routes.txt", "route_id,route_short_name,route_type\nR,R9,2\n",
                "trips.txt", "route_id,service_id,trip_id\nR,S,T\n",
                "calendar.txt", "service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,"
                        + "end_date\nS," + calendar + "\n",
                "stop_times.txt", "trip_id,arrival_time,departure_time,stop_id,stop_sequence\n"
                        + "T,12:00:00,12:00:00,A,1\nT,12:30:00,12:30:00,B,2\n"));
    }

    private static ServiceDays directTrainsDays(TransitGraph graph, NetworkMode mode) {
        List<String> ids = graph.getAllStations().keySet().stream()
                .sorted(Comparator.comparing(StopIds::rawId)).toList();
        return GtfsTestFixtures.search(graph).search(new SearchOptions(ids.getFirst(), 0, 0, 180, mode,
                SearchHorizon.FOUR_WEEKS), NativeReachabilitySearch.NO_DEADLINE, round -> { })
                .rideList(ids.getLast()).runningDays();
    }

    @Test
    void theModeOfARequestDecidesWhatItsJourneyRides() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "beta", "mu");
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(graph);
        ReachabilityService service = GtfsTestFixtures.reachabilityService(graph, cache);

        ReachableStation lake = service.journey(VISITOR, request("theoretical"), "mu:M3").orElseThrow();

        assertThat(lake.getLegs()).filteredOn(leg -> "TRAIN".equals(leg.getType()))
                .extracting(JourneyLeg::getDaysEstimated).containsExactly(null, true, true);
        assertThat(service.journey(VISITOR, request(null), "mu:M3")).isEmpty();
        assertThat(service.journey(VISITOR, request("live"), "mu:M3")).isEmpty();
        assertThat(cache.contains(new SearchOptions(START_ID, MAX_TRANSFERS, 0, 180, NetworkMode.THEORETICAL,
                SearchHorizon.FOUR_WEEKS)))
                .isTrue();
        assertThat(cache.contains(liveOptions(START_ID, MAX_TRANSFERS))).isTrue();
    }

    @Test
    void anExpiredFeedsTripsCountForAStationsConnectionsOnlyInTheModesThatRideThem() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "beta", "mu");

        assertThat(graph.nextStationCount("mu:M2")).isZero();
        assertThat(graph.stoppingTripCount("mu:M2", NetworkMode.LIVE)).isZero();
        assertThat(graph.stoppingTripCount("mu:M2", NetworkMode.THEORETICAL)).isEqualTo(2);
        assertThat(graph.nextStationCount("beta:B1")).isEqualTo(1);
    }

    @Test
    void anExpiredFeedsStationsAreFoundAsStartsOnlyInTheTheoreticalMode() throws IOException {
        StationSearchIndex index = new StationSearchIndex(GtfsTestFixtures.load(tempDir, "beta", "mu"));

        assertThat(index.search("Mu Town", 10, NetworkMode.LIVE)).isEmpty();
        assertThat(index.search("Mu Town", 10, NetworkMode.THEORETICAL)).extracting(Station::getId)
                .containsExactly("mu:M2");
        assertThat(index.search("Mu Town", 10, NetworkMode.NETWORK)).extracting(Station::getId)
                .containsExactly("mu:M2");
        assertThat(index.search("Border", 10, NetworkMode.THEORETICAL))
                .isEqualTo(index.search("Border", 10, NetworkMode.LIVE));
    }

    // mu moved into the test borders' made-up country KA, as it lies in no country where it is
    @Test
    void dataWithOnlyExpiredFeedsIsLoadedAndCoversTheirCountryOnlyInTheTheoreticalMode() throws IOException {
        TransitGraph graph = GtfsTestFixtures.loadEdited(tempDir, "mu", text -> text
                .replace("47.5000,17.5000", "50.5000,30.2000")
                .replace("47.4000,17.6000", "50.5000,30.4000")
                .replace("47.3000,17.7000", "50.5000,30.6000"));

        assertThat(graph.isDataLoaded()).isTrue();
        assertThat(CoverageService.byMode(graph.served()).get(NetworkMode.LIVE).getCountries()).isEmpty();
        assertThat(CoverageService.byMode(graph.served()).get(NetworkMode.THEORETICAL).getCountries())
                .containsExactly("KA");
    }

    // Mondays and Thursdays, but Christmas (a Thursday) off; and a Saturday train that ended 5 weeks before the feed
    @Test
    void theRollingCalendarRepeatsEachWeekdayOfTheLastFourWeeksOverTheLookAhead() {
        LocalDate today = LocalDate.of(2026, 1, 1);
        ServiceDays mondaysAndThursdays = days(LocalDate.of(2025, 11, 3), MU_LAST_DAY,
                Set.of(DayOfWeek.MONDAY, DayOfWeek.THURSDAY), LocalDate.of(2025, 12, 25));
        ServiceDays earlySaturdays = days(LocalDate.of(2025, 10, 4), LocalDate.of(2025, 11, 22),
                Set.of(DayOfWeek.SATURDAY), null);

        Map<String, ServiceDays> rolling = RollingCalendar.repeated(
                Map.of("MT", mondaysAndThursdays, "SA", earlySaturdays),
                (int) MU_LAST_DAY.toEpochDay(), (int) today.toEpochDay());

        List<LocalDate> rolled = rolling.get("MT").epochDays().mapToObj(LocalDate::ofEpochDay).toList();
        assertThat(rolled).allMatch(day -> day.getDayOfWeek() == DayOfWeek.MONDAY
                || day.getDayOfWeek() == DayOfWeek.THURSDAY);
        assertThat(rolled.getFirst()).isEqualTo(today);
        assertThat(rolled.getLast()).isAfterOrEqualTo(today.plusDays(RollingCalendar.ROLLED_DAYS - 7));
        assertThat(rolled).hasSize(2 * RollingCalendar.ROLLED_DAYS / 7);
        assertThat(rolling.get("SA").isEmpty()).isTrue();
    }

    private static Map<String, CompactResult.PathSummary> paths(TransitGraph graph, NetworkMode mode) {
        Map<String, CompactResult.PathSummary> paths = new TreeMap<>();
        GtfsTestFixtures.search(graph).search(new SearchOptions(START_ID, MAX_TRANSFERS, 0, 180,
                mode, SearchHorizon.FOUR_WEEKS), NativeReachabilitySearch.NO_DEADLINE, round -> { })
                .forEachStation(paths::put);
        return paths;
    }

    private static SearchRequest request(String mode) {
        return new SearchRequest(START_ID, MAX_TRANSFERS, 0, 180, null, mode, null);
    }

    private static ServiceDays days(LocalDate first, LocalDate last, Set<DayOfWeek> weekdays, LocalDate holiday) {
        BitSet bits = new BitSet();
        for (LocalDate day = first; !day.isAfter(last); day = day.plusDays(1)) {
            if (weekdays.contains(day.getDayOfWeek()) && !day.equals(holiday)) bits.set((int) DAYS.between(first, day));
        }
        return ServiceDays.of(bits, (int) first.toEpochDay());
    }
}
